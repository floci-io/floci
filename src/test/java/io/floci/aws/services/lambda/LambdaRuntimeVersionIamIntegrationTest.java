package io.floci.aws.services.lambda;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.EnforcementFixtures.UserCredentials;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.LambdaCodeFixtures;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.core.SdkBytes;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.lambda.LambdaClient;
import software.amazon.awssdk.services.lambda.model.LambdaException;
import software.amazon.awssdk.services.lambda.model.UpdateRuntimeOn;

import java.net.URI;
import java.util.UUID;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Pinning a function to a customer-managed runtime's version is checked as {@code lambda:AssociateRuntimeVersion} on
 * that version: "lambda:AssociateRuntimeVersion - Lets the caller set a function to a specific runtime version by
 * using the Manual runtime update mode. The resource is the runtime version ARN", checked on
 * "PutRuntimeManagementConfig, to set a function to a specific runtime version" (Lambda Developer Guide, permissions of
 * customer-managed runtimes). A Lambda-managed runtime version, whose ARN names no account, is not checked as it, nor
 * is a request leaving the version out.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class LambdaRuntimeVersionIamIntegrationTest {

    private static final String ACCOUNT = "741681410005";
    private static final Region REGION = Region.US_EAST_1;
    private static final String LAMBDA_MANAGED = "arn:aws:lambda:us-east-1::runtime:"
            + "0b2e8c1a7f3d4e5b6a7c8d9e0f1a2b3c4d5e6f708192a3b4c5d6e7f8091a2b3c";

    @TestHTTPResource("/")
    URI endpoint;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @Test
    void pinningToACustomerManagedRuntimeVersionIsCheckedAsAssociateRuntimeVersionOnIt() throws Exception {
        String allowed = "arn:aws:lambda:us-east-1:" + ACCOUNT + ":runtime/shared-runtime/version/1";
        String refused = "arn:aws:lambda:us-east-1:" + ACCOUNT + ":runtime/shared-runtime/version/2";
        try (LambdaClient owner = AwsTestClients.create(LambdaClient.builder(), ACCOUNT, REGION, endpoint)) {
            String name = "pinned-" + suffix();
            create(owner, name);
            String user = "pinning-" + suffix();
            String authorization = auth(ACCOUNT, REGION.id(), "iam");
            UserCredentials credentials = EnforcementFixtures.createUser(cleanup, endpoint.getPort(), authorization,
                    user);
            EnforcementFixtures.putUserPolicy(endpoint.getPort(), authorization, user, "runtimes", """
                    {"Version":"2012-10-17","Statement":[
                      {"Effect":"Allow","Action":"lambda:PutRuntimeManagementConfig","Resource":"*"},
                      {"Effect":"Allow","Action":"lambda:AssociateRuntimeVersion","Resource":"%s"}]}"""
                    .formatted(allowed));
            try (LambdaClient caller = AwsTestClients.create(LambdaClient.builder(), credentials.accessKeyId(),
                    credentials.secretAccessKey(), REGION, endpoint)) {
                denied(() -> pin(caller, name, refused));
                assertEquals(allowed, pin(caller, name, allowed));
                assertEquals(LAMBDA_MANAGED, pin(caller, name, LAMBDA_MANAGED));
                assertEquals(UpdateRuntimeOn.AUTO, caller.putRuntimeManagementConfig(r -> r.functionName(name)
                        .updateRuntimeOn(UpdateRuntimeOn.AUTO)).updateRuntimeOn());
            }
        }
    }

    private String pin(LambdaClient caller, String name, String version) {
        return caller.putRuntimeManagementConfig(r -> r.functionName(name).updateRuntimeOn(UpdateRuntimeOn.MANUAL)
                .runtimeVersionArn(version)).runtimeVersionArn();
    }

    private void create(LambdaClient owner, String name) {
        String role = AwsArnUtils.Arn.global("aws", "iam", ACCOUNT, "role/runtimes").toString();
        owner.createFunction(r -> r.functionName(name).runtime("nodejs22.x").handler("index.handler").role(role)
                .code(code -> code.zipFile(SdkBytes.fromByteArray(LambdaCodeFixtures.nodeJsZip(
                        "exports.handler = async () => 'ok';")))));
        // The cleanup runs after the test has closed `owner`, so it opens a client of its own.
        cleanup.register(() -> {
            try (LambdaClient client = AwsTestClients.create(LambdaClient.builder(), ACCOUNT, REGION, endpoint)) {
                client.deleteFunction(r -> r.functionName(name));
            }
        });
    }

    private static void denied(Runnable call) {
        LambdaException e = assertThrows(LambdaException.class, call::run);
        assertEquals(403, e.statusCode());
        String message = e.awsErrorDetails().errorMessage();
        assertTrue(message.contains("is not authorized to perform: lambda:AssociateRuntimeVersion"), message);
    }

    private static String suffix() {
        return UUID.randomUUID().toString().substring(0, 8);
    }
}
