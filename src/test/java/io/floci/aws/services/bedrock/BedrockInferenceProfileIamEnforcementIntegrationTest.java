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
import software.amazon.awssdk.services.bedrock.model.InferenceProfileModelSource;
import software.amazon.awssdk.services.bedrock.model.ResourceNotFoundException;

import java.util.UUID;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * GetInferenceProfile is checked on the inference profile its {@code inferenceProfileIdentifier} names, by its ID or
 * its ARN, as the user guide's page on viewing an inference profile says a request names it: a system-defined profile
 * as the Region's {@code inference-profile}, an application one as its {@code application-inference-profile}.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class BedrockInferenceProfileIamEnforcementIntegrationTest {

    private static final String ACCOUNT = "000000000000";
    private static final String SYSTEM_PROFILE_ARN = "arn:aws:bedrock:us-east-1:" + ACCOUNT + ":inference-profile/";
    private static final String DENIED_SYSTEM = "us.amazon.nova-micro-v1:0";
    private static final String ALLOWED_SYSTEM = "us.amazon.nova-lite-v1:0";
    private static final String MODEL_ARN = "arn:aws:bedrock:us-east-1::foundation-model/amazon.nova-micro-v1:0";

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @Test
    void aDenyOnOneSystemProfileRefusesGettingItByItsIdOrItsArnAndNotAnother() {
        String denied = SYSTEM_PROFILE_ARN + DENIED_SYSTEM;
        String allowed = SYSTEM_PROFILE_ARN + ALLOWED_SYSTEM;
        try (BedrockClient user = userWith(denyOn(denied))) {
            assertEquals(allowed, user.getInferenceProfile(r -> r.inferenceProfileIdentifier(ALLOWED_SYSTEM))
                    .inferenceProfileArn());
            assertEquals(allowed, user.getInferenceProfile(r -> r.inferenceProfileIdentifier(allowed))
                    .inferenceProfileArn());

            assertRefusedOn(denied, () -> user.getInferenceProfile(r -> r.inferenceProfileIdentifier(DENIED_SYSTEM)));
            assertRefusedOn(denied, () -> user.getInferenceProfile(r -> r.inferenceProfileIdentifier(denied)));
        }
    }

    @Test
    void aDenyOnOneApplicationProfileRefusesGettingItByItsIdOrItsArnAndNotAnother() {
        try (BedrockClient root = AwsTestClients.create(BedrockClient.builder(), ACCOUNT, Region.US_EAST_1)) {
            String denied = create(root);
            try {
                String allowed = create(root);
                try (BedrockClient user = userWith(denyOn(denied))) {
                    assertEquals(allowed, user.getInferenceProfile(r -> r.inferenceProfileIdentifier(idOf(allowed)))
                            .inferenceProfileArn());
                    assertEquals(allowed, user.getInferenceProfile(r -> r.inferenceProfileIdentifier(allowed))
                            .inferenceProfileArn());

                    assertRefusedOn(denied,
                            () -> user.getInferenceProfile(r -> r.inferenceProfileIdentifier(idOf(denied))));
                    assertRefusedOn(denied,
                            () -> user.getInferenceProfile(r -> r.inferenceProfileIdentifier(denied)));
                } finally {
                    root.deleteInferenceProfile(r -> r.inferenceProfileIdentifier(allowed));
                }
            } finally {
                root.deleteInferenceProfile(r -> r.inferenceProfileIdentifier(denied));
            }
        }
    }

    @Test
    void aGrantOfOneProfileCoversGettingItAndNoOther() {
        try (BedrockClient user = userWith("""
                {"Version":"2012-10-17","Statement":[
                  {"Effect":"Allow","Action":"bedrock:GetInferenceProfile","Resource":"%s"}]}"""
                .formatted(SYSTEM_PROFILE_ARN + ALLOWED_SYSTEM))) {
            assertEquals(SYSTEM_PROFILE_ARN + ALLOWED_SYSTEM, user.getInferenceProfile(
                    r -> r.inferenceProfileIdentifier(ALLOWED_SYSTEM)).inferenceProfileArn());
            assertRefusedOn(SYSTEM_PROFILE_ARN + DENIED_SYSTEM,
                    () -> user.getInferenceProfile(r -> r.inferenceProfileIdentifier(DENIED_SYSTEM)));
        }
    }

    @Test
    void anArnOfAProfileFlociHoldsNoneOfIsCheckedAsGiven() {
        // Another Region's profile, which the us-east-1 lookup refuses, is still the resource the request names.
        String elsewhere = "arn:aws:bedrock:us-west-2:" + ACCOUNT + ":inference-profile/" + DENIED_SYSTEM;
        try (BedrockClient user = userWith(denyOn(elsewhere))) {
            assertRefusedOn(elsewhere, () -> user.getInferenceProfile(r -> r.inferenceProfileIdentifier(elsewhere)));
        }
    }

    @Test
    void anIdNamingNoProfileIsRefusedByTheHandler() {
        try (BedrockClient user = userWith(denyOn(SYSTEM_PROFILE_ARN + DENIED_SYSTEM))) {
            assertThrows(ResourceNotFoundException.class,
                    () -> user.getInferenceProfile(r -> r.inferenceProfileIdentifier("us.amazon.no-such-model-v1:0")));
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

    /** A policy allowing every Bedrock action on every resource and denying GetInferenceProfile on the one given. */
    private static String denyOn(String resource) {
        return """
                {"Version":"2012-10-17","Statement":[
                  {"Effect":"Allow","Action":"bedrock:*","Resource":"*"},
                  {"Effect":"Deny","Action":"bedrock:GetInferenceProfile","Resource":"%s"}]}""".formatted(resource);
    }

    private static void assertRefusedOn(String resource, Executable call) {
        BedrockException error = assertThrows(BedrockException.class, call);
        assertEquals("AccessDeniedException", error.awsErrorDetails().errorCode());
        assertTrue(error.awsErrorDetails().errorMessage().contains(
                "is not authorized to perform: bedrock:GetInferenceProfile on resource: " + resource),
                error.awsErrorDetails().errorMessage());
    }

    /** A new application inference profile of the model, by its ARN. */
    private static String create(BedrockClient client) {
        return client.createInferenceProfile(r -> r.inferenceProfileName("iam-profile-" + UUID.randomUUID())
                .modelSource(InferenceProfileModelSource.builder().copyFrom(MODEL_ARN).build())).inferenceProfileArn();
    }

    private static String idOf(String arn) {
        return arn.substring(arn.lastIndexOf('/') + 1);
    }
}
