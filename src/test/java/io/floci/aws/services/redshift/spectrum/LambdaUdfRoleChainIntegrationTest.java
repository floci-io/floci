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
 * A Lambda UDF whose role chain ends in another account is decided by the policies IAM holds for the chain's roles.
 * The function does not exist, so an authorized call gets as far as Lambda and fails there with {@code XX000}, where a
 * refused one fails with {@code 42501}.
 */
@QuarkusTest
@TestProfile(S3IamEnforcementProfile.class)
class LambdaUdfRoleChainIntegrationTest {

    private static final String CLUSTER_ACCOUNT = "000000000000";
    private static final String OTHER_ACCOUNT = "000000000973";
    private static final String REGION = "us-east-1";

    @TestHTTPResource("/")
    URI endpoint;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @Inject
    LambdaUdfInvoker invoker;

    @Test
    void aChainEndingInAnotherAccountMayInvokeWhatItsLastRoleMay() {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        String functionArn = "arn:aws:lambda:" + REGION + ":" + OTHER_ACCOUNT + ":function:missing-" + suffix;
        String lastName = "udf-last-" + suffix;
        String lastArn = "arn:aws:iam::" + OTHER_ACCOUNT + ":role/" + lastName;
        String first = redshiftRole("udf-first-" + suffix, "sts:AssumeRole", lastArn);
        // trusted by the last role, but not allowed to assume it by its own policies
        String unable = redshiftRole("udf-unable-" + suffix, "s3:GetObject", "*");
        String untrusted = redshiftRole("udf-untrusted-" + suffix, "sts:AssumeRole", lastArn);
        EnforcementFixtures.createRole(cleanup, endpoint.getPort(), OTHER_ACCOUNT, "/", lastName,
                EnforcementFixtures.trustPolicy("{\"AWS\":[\"" + first + "\",\"" + unable + "\"]}"),
                EnforcementFixtures.policyOf(
                        EnforcementFixtures.statement("Allow", "lambda:InvokeFunction", functionArn)));

        SpectrumSqlException reachedLambda = failure(first + "," + lastArn, functionArn);
        assertThat(reachedLambda.getMessage(), reachedLambda.sqlState(), equalTo("XX000"));

        assertRefused("could not be assumed by", unable + "," + lastArn, functionArn);
        assertRefused("could not be assumed by", untrusted + "," + lastArn, functionArn);
        assertRefused("lambda:InvokeFunction", first + "," + lastArn, functionArn + "-other");
        assertRefused("belongs to another account", lastArn, functionArn);
    }

    private String redshiftRole(String name, String action, String resource) {
        return EnforcementFixtures.createRole(cleanup, endpoint.getPort(), CLUSTER_ACCOUNT, "/", name,
                EnforcementFixtures.serviceTrust("redshift.amazonaws.com"),
                EnforcementFixtures.policyOf(EnforcementFixtures.statement("Allow", action, resource)));
    }

    private void assertRefused(String message, String iamRole, String functionArn) {
        SpectrumSqlException refused = failure(iamRole, functionArn);
        assertThat(refused.getMessage(), refused.sqlState(), equalTo("42501"));
        assertThat(refused.getMessage(), containsString(message));
    }

    private SpectrumSqlException failure(String iamRole, String functionArn) {
        SpectrumSession session = new SpectrumSession(CLUSTER_ACCOUNT, CLUSTER_ACCOUNT + ":cluster-1", "dev",
                List.of(), false);
        ExternalFunctionBinding function = new ExternalFunctionBinding(CLUSTER_ACCOUNT, session.clusterKey(), "dev",
                "public", "f", List.of("integer"), "integer", "STABLE", functionArn, iamRole, 0, 10, 1024);
        return assertThrows(SpectrumSqlException.class, () -> RequestScopes.runAs(CLUSTER_ACCOUNT,
                () -> {
                    invoker.invoke(function, session, REGION, "u", 1, List.of(List.of("1")));
                }));
    }
}
