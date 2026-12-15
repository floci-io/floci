package io.floci.aws.services.lambda;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.EnforcementFixtures.UserCredentials;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.lambda.LambdaClient;
import software.amazon.awssdk.services.lambda.model.LambdaException;
import software.amazon.awssdk.services.lambda.model.PublishLayerVersionResponse;

import java.net.URI;
import java.util.UUID;

import static io.floci.aws.services.lambda.LambdaLayerFixtures.publishLayerVersion;
import static io.floci.aws.testing.EnforcementFixtures.auth;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A layer version's policy is what lets another account read it: "To use a layer in another account, the owner of
 * that account must grant your account permission in a resource-based policy" (Lambda Developer Guide, adding layers).
 * A caller in another account whose own policy allows {@code lambda:GetLayerVersion} is refused it on the owner's
 * version until the owner grants that account, after which IAM no longer refuses it.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class LambdaLayerVersionPolicyIamIntegrationTest {

    private static final String OWNER = "741681410004";
    private static final String READER = "100000000012";

    @TestHTTPResource("/")
    URI endpoint;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @Test
    void anotherAccountReadsALayerVersionOnlyOnceItsOwnerGrantsIt() throws Exception {
        String name = "shared-layer-" + UUID.randomUUID().toString().substring(0, 8);
        try (LambdaClient owner = AwsTestClients.create(LambdaClient.builder(), OWNER, Region.US_EAST_1, endpoint)) {
            PublishLayerVersionResponse layer = publishLayerVersion(owner, name, OWNER, Region.US_EAST_1, endpoint,
                    cleanup);
            String user = "layer-reader-" + UUID.randomUUID().toString().substring(0, 8);
            String authorization = auth(READER, "iam");
            UserCredentials reader = EnforcementFixtures.createUser(cleanup, endpoint.getPort(), authorization, user);
            EnforcementFixtures.putUserPolicy(endpoint.getPort(), authorization, user, "read-layers", """
                    {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":"lambda:GetLayerVersion",
                    "Resource":"*"}]}""");
            try (LambdaClient other = AwsTestClients.create(LambdaClient.builder(), reader.accessKeyId(),
                    reader.secretAccessKey(), Region.US_EAST_1, endpoint)) {
                LambdaException refused = assertThrows(LambdaException.class,
                        () -> other.getLayerVersionByArn(r -> r.arn(layer.layerVersionArn())));
                assertEquals(403, refused.statusCode());
                assertTrue(refused.awsErrorDetails().errorMessage().contains("lambda:GetLayerVersion"),
                        refused.awsErrorDetails().errorMessage());

                owner.addLayerVersionPermission(r -> r.layerName(name).versionNumber(layer.version())
                        .statementId("reader").action("lambda:GetLayerVersion").principal(READER));
                int status;
                try {
                    other.getLayerVersionByArn(r -> r.arn(layer.layerVersionArn()));
                    status = 200;
                } catch (LambdaException e) {
                    status = e.statusCode();
                }
                assertNotEquals(403, status, "IAM still refuses the account the layer's owner granted");
            }
        }
    }
}
