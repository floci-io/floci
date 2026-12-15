package io.floci.aws.services.bedrock;

import io.floci.aws.testing.AwsTestClients;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.bedrock.BedrockClient;
import software.amazon.awssdk.services.bedrock.model.CreateInferenceProfileResponse;
import software.amazon.awssdk.services.bedrock.model.FoundationModelDetails;
import software.amazon.awssdk.services.bedrock.model.GetInferenceProfileResponse;
import software.amazon.awssdk.services.bedrock.model.InferenceProfileModel;
import software.amazon.awssdk.services.bedrock.model.InferenceProfileType;
import software.amazon.awssdk.services.bedrock.model.ResourceNotFoundException;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

@QuarkusTest
class BedrockClaudeSonnet46CatalogIntegrationTest {

    private static final String ACCOUNT = "741623800031";
    private static final String MODEL = "anthropic.claude-sonnet-4-6";
    private static final String GLOBAL_PROFILE = "global." + MODEL;

    @Test
    void globalProfileIsSystemDefinedWithTheRegionlessAndTheSourceRegionModel() {
        try (BedrockClient client = AwsTestClients.create(BedrockClient.builder(), ACCOUNT, Region.US_EAST_1)) {
            GetInferenceProfileResponse profile = client.getInferenceProfile(request -> request
                    .inferenceProfileIdentifier(GLOBAL_PROFILE));
            assertEquals(InferenceProfileType.SYSTEM_DEFINED, profile.type());
            assertEquals("arn:aws:bedrock:us-east-1:" + ACCOUNT + ":inference-profile/" + GLOBAL_PROFILE,
                    profile.inferenceProfileArn());
            assertEquals(List.of("arn:aws:bedrock:::foundation-model/" + MODEL,
                            "arn:aws:bedrock:us-east-1::foundation-model/" + MODEL),
                    profile.models().stream().map(InferenceProfileModel::modelArn).toList());
        }
    }

    @Test
    void globalProfileIsNotListedFromARegionOutsideItsCard() {
        try (BedrockClient client = AwsTestClients.create(BedrockClient.builder(), ACCOUNT, Region.CN_NORTH_1)) {
            assertThrows(ResourceNotFoundException.class, () -> client.getInferenceProfile(request -> request
                    .inferenceProfileIdentifier(GLOBAL_PROFILE)));
        }
    }

    @Test
    void applicationProfileCanCopyTheGlobalProfile() {
        try (BedrockClient client = AwsTestClients.create(BedrockClient.builder(), ACCOUNT, Region.US_EAST_1)) {
            CreateInferenceProfileResponse created = client.createInferenceProfile(request -> request
                    .inferenceProfileName("sonnet-46-app")
                    .modelSource(source -> source.copyFrom("arn:aws:bedrock:us-east-1:" + ACCOUNT
                            + ":inference-profile/" + GLOBAL_PROFILE)));
            assertEquals(InferenceProfileType.APPLICATION, client.getInferenceProfile(request -> request
                    .inferenceProfileIdentifier(created.inferenceProfileArn())).type());
        }
    }

    @Test
    void geoProfilesFollowTheModelCard() {
        try (BedrockClient client = AwsTestClients.create(BedrockClient.builder(), ACCOUNT, Region.AP_SOUTHEAST_6)) {
            assertEquals(List.of("arn:aws:bedrock:ap-southeast-2::foundation-model/" + MODEL,
                    "arn:aws:bedrock:ap-southeast-4::foundation-model/" + MODEL,
                    "arn:aws:bedrock:ap-southeast-6::foundation-model/" + MODEL),
                    client.getInferenceProfile(request -> request.inferenceProfileIdentifier("au." + MODEL))
                            .models().stream().map(InferenceProfileModel::modelArn).toList());
        }
        try (BedrockClient client = AwsTestClients.create(BedrockClient.builder(), ACCOUNT, Region.AP_NORTHEAST_1)) {
            assertEquals(2, client.getInferenceProfile(request -> request
                    .inferenceProfileIdentifier("jp." + MODEL)).models().size());
        }
    }

    @Test
    void foundationModelIsServedInRegionInLondonAndThroughAProfileElsewhere() {
        try (BedrockClient client = AwsTestClients.create(BedrockClient.builder(), ACCOUNT, Region.EU_WEST_2)) {
            FoundationModelDetails model = client.getFoundationModel(request -> request.modelIdentifier(MODEL))
                    .modelDetails();
            assertEquals("Claude Sonnet 4.6", model.modelName());
            assertEquals(List.of("ON_DEMAND", "INFERENCE_PROFILE"), model.inferenceTypesSupportedAsStrings());
        }
        try (BedrockClient client = AwsTestClients.create(BedrockClient.builder(), ACCOUNT, Region.US_EAST_1)) {
            assertEquals(List.of("INFERENCE_PROFILE"), client.getFoundationModel(request -> request
                    .modelIdentifier(MODEL)).modelDetails().inferenceTypesSupportedAsStrings());
        }
    }
}
