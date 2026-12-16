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
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.bedrockruntime.BedrockRuntimeClient;
import software.amazon.awssdk.services.bedrockruntime.model.BedrockRuntimeException;
import software.amazon.awssdk.services.bedrockruntime.model.ContentBlock;
import software.amazon.awssdk.services.bedrockruntime.model.ConversationRole;
import software.amazon.awssdk.services.bedrockruntime.model.Message;

import java.util.UUID;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * Inference through a global cross-Region inference profile is checked on the profile, the regionless foundation
 * model and the caller's Region's model, in the order GetInferenceProfile lists them, as AWS checks it.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class BedrockGlobalProfileIamEnforcementIntegrationTest {

    private static final String ACCOUNT = "000000000000";
    private static final String MODEL = "anthropic.claude-sonnet-4-6";
    private static final String GLOBAL_PROFILE = "global." + MODEL;
    private static final String PROFILE_ARN =
            "arn:aws:bedrock:us-east-1:" + ACCOUNT + ":inference-profile/" + GLOBAL_PROFILE;
    private static final String REGIONLESS_MODEL_ARN = "arn:aws:bedrock:::foundation-model/" + MODEL;
    // Inference naming no project is also checked on the account's default project, as the API reference says.
    private static final String DEFAULT_PROJECT_ARN = "arn:aws:bedrock:*:" + ACCOUNT + ":project/default";

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @Test
    void aDenyOnTheRegionlessModelRefusesTheGlobalProfileAndNotTheModelItself() {
        try (BedrockRuntimeClient user = userWith("""
                {"Version":"2012-10-17","Statement":[
                  {"Effect":"Allow","Action":"bedrock:InvokeModel","Resource":"*"},
                  {"Effect":"Deny","Action":"bedrock:InvokeModel","Resource":"%s"}]}"""
                .formatted(REGIONLESS_MODEL_ARN))) {
            assertRefusedOn(REGIONLESS_MODEL_ARN, user, GLOBAL_PROFILE);
            assertRefusedOn(REGIONLESS_MODEL_ARN, user, PROFILE_ARN);
            assertDoesNotThrow(() -> converse(user, MODEL));
        }
    }

    @Test
    void theUserGuidesPolicyForGlobalProfilesAllowsIt() {
        try (BedrockRuntimeClient user = userWith("""
                {"Version":"2012-10-17","Statement":[
                  {"Effect":"Allow","Action":"bedrock:InvokeModel","Resource":[
                    "%s",
                    "arn:aws:bedrock:us-east-1::foundation-model/%s",
                    "%s",
                    "%s"]}]}""".formatted(PROFILE_ARN, MODEL, REGIONLESS_MODEL_ARN, DEFAULT_PROJECT_ARN))) {
            assertDoesNotThrow(() -> converse(user, GLOBAL_PROFILE));
        }
    }

    @Test
    void theProfileAndEveryRegionalModelWithoutTheRegionlessOneIsRefusedOnTheRegionlessOne() {
        try (BedrockRuntimeClient user = userWith("""
                {"Version":"2012-10-17","Statement":[
                  {"Effect":"Allow","Action":"bedrock:InvokeModel","Resource":[
                    "%s",
                    "arn:aws:bedrock:??-*-?::foundation-model/%s",
                    "%s"]}]}""".formatted(PROFILE_ARN, MODEL, DEFAULT_PROJECT_ARN))) {
            assertRefusedOn(REGIONLESS_MODEL_ARN, user, GLOBAL_PROFILE);
            assertDoesNotThrow(() -> converse(user, MODEL));
        }
    }

    @Test
    void theProfileAndTheRegionlessModelAloneIsRefusedOnTheCallersRegionsModel() {
        try (BedrockRuntimeClient user = userWith("""
                {"Version":"2012-10-17","Statement":[
                  {"Effect":"Allow","Action":"bedrock:InvokeModel","Resource":["%s","%s","%s"]}]}"""
                .formatted(PROFILE_ARN, REGIONLESS_MODEL_ARN, DEFAULT_PROJECT_ARN))) {
            assertRefusedOn("arn:aws:bedrock:us-east-1::foundation-model/" + MODEL, user, GLOBAL_PROFILE);
        }
    }

    private BedrockRuntimeClient userWith(String policy) {
        String userName = "bedrock-global-" + UUID.randomUUID().toString().substring(0, 8);
        EnforcementFixtures.UserCredentials credentials = EnforcementFixtures.createUser(
                cleanup, RestAssured.port, auth(ACCOUNT, "iam"), userName);
        EnforcementFixtures.putUserPolicy(RestAssured.port, auth(ACCOUNT, "iam"), userName, "p", policy);
        return AwsTestClients.create(BedrockRuntimeClient.builder(), credentials.accessKeyId(), Region.US_EAST_1);
    }

    private static void assertRefusedOn(String resource, BedrockRuntimeClient user, String modelId) {
        BedrockRuntimeException error = assertThrows(BedrockRuntimeException.class, () -> converse(user, modelId));
        assertEquals("AccessDeniedException", error.awsErrorDetails().errorCode());
        assertThat(error.awsErrorDetails().errorMessage(), containsString("on resource: " + resource + " "));
    }

    private static void converse(BedrockRuntimeClient user, String modelId) {
        user.converse(request -> request.modelId(modelId).messages(Message.builder()
                .role(ConversationRole.USER).content(ContentBlock.fromText("hi")).build()));
    }
}
