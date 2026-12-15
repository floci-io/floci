package io.floci.aws.services.bedrock;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.RestAssured;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.api.function.Executable;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.bedrock.BedrockClient;
import software.amazon.awssdk.services.bedrock.model.BedrockException;
import software.amazon.awssdk.services.bedrock.model.CreateInferenceProfileResponse;
import software.amazon.awssdk.services.bedrock.model.InferenceProfileModelSource;

import java.util.UUID;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * GetInferenceProfile is checked on the profile its identifier names, as AWS was measured to: a system profile id as
 * the request Region's {@code inference-profile/<id>}, an application profile id as its
 * {@code application-inference-profile/<id>}, and an ARN as itself, the refusal naming the same ARN either way.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class BedrockInferenceProfileIamEnforcementIntegrationTest {

    private static final String ACCOUNT = "000000000000";
    private static final String DENIED_SYSTEM = "us.amazon.nova-micro-v1:0";
    private static final String ALLOWED_SYSTEM = "us.amazon.nova-lite-v1:0";

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @Test
    void aDenyOnOneSystemProfileRefusesGetInferenceProfileOnItAndNotOnAnother() {
        try (BedrockClient root = AwsTestClients.create(BedrockClient.builder(), ACCOUNT, Region.US_EAST_1)) {
            String deniedArn = root.getInferenceProfile(r -> r.inferenceProfileIdentifier(DENIED_SYSTEM))
                    .inferenceProfileArn();
            try (BedrockClient user = userWith(denyGetOn(deniedArn))) {
                assertEquals(ALLOWED_SYSTEM, user.getInferenceProfile(r -> r.inferenceProfileIdentifier(
                        ALLOWED_SYSTEM)).inferenceProfileId());
                assertRefusedOn(deniedArn, () -> user.getInferenceProfile(r -> r.inferenceProfileIdentifier(
                        DENIED_SYSTEM)));
                assertRefusedOn(deniedArn, () -> user.getInferenceProfile(r -> r.inferenceProfileIdentifier(
                        deniedArn)));
            }
        }
    }

    @Test
    void aDenyOnOneApplicationProfileRefusesGetInferenceProfileOnItByIdAndByArnAndNotOnAnother() {
        try (BedrockClient root = AwsTestClients.create(BedrockClient.builder(), ACCOUNT, Region.US_EAST_1)) {
            String model = root.getFoundationModel(r -> r.modelIdentifier("amazon.nova-micro-v1:0"))
                    .modelDetails().modelArn();
            CreateInferenceProfileResponse denied = create(root, model);
            CreateInferenceProfileResponse allowed = create(root, model);
            String deniedId = root.getInferenceProfile(r -> r.inferenceProfileIdentifier(
                    denied.inferenceProfileArn())).inferenceProfileId();
            String allowedId = root.getInferenceProfile(r -> r.inferenceProfileIdentifier(
                    allowed.inferenceProfileArn())).inferenceProfileId();
            try (BedrockClient user = userWith(denyGetOn(denied.inferenceProfileArn()))) {
                assertEquals(allowedId, user.getInferenceProfile(r -> r.inferenceProfileIdentifier(allowedId))
                        .inferenceProfileId());
                assertEquals(allowedId, user.getInferenceProfile(r -> r.inferenceProfileIdentifier(
                        allowed.inferenceProfileArn())).inferenceProfileId());
                assertRefusedOn(denied.inferenceProfileArn(), () -> user.getInferenceProfile(r -> r
                        .inferenceProfileIdentifier(deniedId)));
                assertRefusedOn(denied.inferenceProfileArn(), () -> user.getInferenceProfile(r -> r
                        .inferenceProfileIdentifier(denied.inferenceProfileArn())));
            }
        }
    }

    /** A client for a new user under the policy given. */
    private BedrockClient userWith(String policy) {
        String userName = "bedrock-profile-iam-" + UUID.randomUUID();
        EnforcementFixtures.UserCredentials credentials = EnforcementFixtures.createUser(
                cleanup, RestAssured.port, auth(ACCOUNT, "iam"), userName);
        EnforcementFixtures.putUserPolicy(RestAssured.port, auth(ACCOUNT, "iam"), userName, "p", policy);
        return AwsTestClients.create(BedrockClient.builder(), credentials.accessKeyId(), Region.US_EAST_1);
    }

    /** A policy allowing GetInferenceProfile on every resource and denying it on the one given. */
    private static String denyGetOn(String resource) {
        return """
                {"Version":"2012-10-17","Statement":[
                  {"Effect":"Allow","Action":"bedrock:GetInferenceProfile","Resource":"*"},
                  {"Effect":"Deny","Action":"bedrock:GetInferenceProfile","Resource":"%s"}]}""".formatted(resource);
    }

    private static void assertRefusedOn(String arn, Executable call) {
        BedrockException error = assertThrows(BedrockException.class, call);
        assertEquals("AccessDeniedException", error.awsErrorDetails().errorCode());
        assertTrue(error.awsErrorDetails().errorMessage().contains("bedrock:GetInferenceProfile on resource: " + arn),
                error.awsErrorDetails().errorMessage());
    }

    /** Creates an application inference profile and registers its delete, which runs even when the test fails. */
    private CreateInferenceProfileResponse create(BedrockClient client, String model) {
        CreateInferenceProfileResponse created = client.createInferenceProfile(r -> r
                .inferenceProfileName("iam-profile-" + UUID.randomUUID())
                .modelSource(InferenceProfileModelSource.builder().copyFrom(model).build()));
        String arn = created.inferenceProfileArn();
        cleanup.register(() -> {
            try (BedrockClient root = AwsTestClients.create(BedrockClient.builder(), ACCOUNT, Region.US_EAST_1)) {
                root.deleteInferenceProfile(r -> r.inferenceProfileIdentifier(arn));
            }
        });
        return created;
    }
}
