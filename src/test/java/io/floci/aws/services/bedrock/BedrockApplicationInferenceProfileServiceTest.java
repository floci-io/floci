package io.floci.aws.services.bedrock;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.AwsRegions;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.bedrock.model.ApplicationInferenceProfile;
import io.floci.aws.services.kms.KmsService;
import io.floci.core.storage.InMemoryStorage;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

class BedrockApplicationInferenceProfileServiceTest {

    private static final String REGION = "us-east-1";
    private static final String ACCOUNT = "000000000000";
    private static final String MODEL_ARN =
            "arn:aws:bedrock:us-east-1::foundation-model/amazon.nova-micro-v1:0";
    private static final String SYSTEM_PROFILE_ARN =
            "arn:aws:bedrock:us-east-1:" + ACCOUNT + ":inference-profile/us.amazon.nova-lite-v1:0";

    private final InMemoryStorage<String, ApplicationInferenceProfile> profiles = new InMemoryStorage<>();
    private final BedrockService service = serviceFor(ACCOUNT);

    private BedrockService serviceFor(String account) {
        return new BedrockService(new InMemoryStorage<>(), new InMemoryStorage<>(), profiles, new InMemoryStorage<>(),
                new RegionResolver(REGION, account), JacksonConfig.jsonMapper(), mock(KmsService.class));
    }

    @Test
    void applicationProfilePersistsAndIsListedAlongsideSystemProfiles() {
        ApplicationInferenceProfile created = service.createApplicationInferenceProfile(
                "my profile", "test profile", MODEL_ARN, Map.of("team", "ml"), REGION);
        BedrockService restarted = serviceFor(ACCOUNT);

        assertEquals("arn:aws:bedrock:us-east-1:" + ACCOUNT + ":application-inference-profile/"
                + created.getInferenceProfileId(), created.getInferenceProfileArn());
        assertEquals(List.of(MODEL_ARN), restarted.getApplicationInferenceProfile(
                created.getInferenceProfileArn(), REGION).getModels());
        assertEquals(created.getInferenceProfileId(), restarted.getInferenceProfile(
                created.getInferenceProfileId(), REGION).inferenceProfileId());
        assertEquals("APPLICATION", restarted.getInferenceProfile(
                created.getInferenceProfileArn(), REGION).type());
        assertEquals(List.of(created.getInferenceProfileId()), restarted.listInferenceProfiles(
                "APPLICATION", null, null, REGION).items().stream()
                .map(BedrockService.InferenceProfileView::inferenceProfileId).toList());
        assertTrue(restarted.listInferenceProfiles(null, null, null, REGION).items().stream()
                .anyMatch(profile -> "SYSTEM_DEFINED".equals(profile.type())));
        assertEquals(Map.of("team", "ml"), restarted.listTags(created.getInferenceProfileArn(), REGION));
    }

    @Test
    void systemProfileSourceCopiesEveryDestinationModelAndTagsRoundTrip() {
        ApplicationInferenceProfile created = service.createApplicationInferenceProfile(
                "cross region", null, SYSTEM_PROFILE_ARN, Map.of(), REGION);
        assertEquals(service.getInferenceProfile("us.amazon.nova-lite-v1:0", REGION).models(),
                created.getModels());

        service.tagResource(created.getInferenceProfileArn(), Map.of("owner", "team"), REGION);
        assertEquals(Map.of("owner", "team"), service.listTags(created.getInferenceProfileArn(), REGION));
        service.untagResource(created.getInferenceProfileArn(), List.of("owner"), REGION);
        assertEquals(Map.of(), service.listTags(created.getInferenceProfileArn(), REGION));
        assertTrue(service.getResources().stream()
                .anyMatch(resource -> created.getInferenceProfileArn().equals(resource.arn())));
    }

    @Test
    void theInferenceTargetAModelIdNamesIsTheModelOrTheProfileAndTheModelOfEachRegionItRoutesTo() {
        assertEquals(List.of(MODEL_ARN), service.inferenceTargetArns("amazon.nova-micro-v1:0", REGION));
        assertEquals(List.of(MODEL_ARN), service.inferenceTargetArns(MODEL_ARN, REGION));
        assertEquals(List.of("arn:aws:bedrock:us-east-1:" + ACCOUNT + ":inference-profile/us.amazon.nova-micro-v1:0",
                        MODEL_ARN, "arn:aws:bedrock:us-east-2::foundation-model/amazon.nova-micro-v1:0",
                        "arn:aws:bedrock:us-west-2::foundation-model/amazon.nova-micro-v1:0"),
                service.inferenceTargetArns("us.amazon.nova-micro-v1:0", REGION));
        ApplicationInferenceProfile application = service.createApplicationInferenceProfile(
                "target", null, MODEL_ARN, Map.of(), REGION);
        assertEquals(List.of(application.getInferenceProfileArn(), MODEL_ARN),
                service.inferenceTargetArns(application.getInferenceProfileArn(), REGION));
        // The runtime invokes any identifier, so one the catalog does not list still names that model, and an ARN
        // naming no profile Floci holds names the resource it is.
        assertEquals(List.of("arn:aws:bedrock:us-east-1::foundation-model/example.unlisted-v1:0"),
                service.inferenceTargetArns("example.unlisted-v1:0", REGION));
        String foreign = "arn:aws:bedrock:us-east-1:111122223333:inference-profile/us.amazon.nova-micro-v1:0";
        assertEquals(List.of(foreign), service.inferenceTargetArns(foreign, REGION));
    }

    @Test
    void aGlobalProfileTargetsTheRegionlessModelThenTheCallersRegionsModel() {
        String profileArn = "arn:aws:bedrock:us-east-1:" + ACCOUNT
                + ":inference-profile/global.anthropic.claude-sonnet-4-6";
        String regionless = "arn:aws:bedrock:::foundation-model/anthropic.claude-sonnet-4-6";
        String regional = "arn:aws:bedrock:us-east-1::foundation-model/anthropic.claude-sonnet-4-6";

        assertEquals(List.of(regionless, regional),
                service.getInferenceProfile("global.anthropic.claude-sonnet-4-6", REGION).models());
        assertEquals(List.of(profileArn, regionless, regional),
                service.inferenceTargetArns("global.anthropic.claude-sonnet-4-6", REGION));
        assertEquals(List.of(profileArn, regionless, regional), service.inferenceTargetArns(profileArn, REGION));
        ApplicationInferenceProfile copy = service.createApplicationInferenceProfile(
                "global copy", null, profileArn, Map.of(), REGION);
        assertEquals(List.of(regionless, regional), copy.getModels());
    }

    @Test
    void everyGlobalProfileTargetsTheRegionlessModelOfTheCallersPartitionInEachSourceRegion() {
        List<BedrockModelCatalog.InferenceProfile> globalProfiles = BedrockModelCatalog.PROFILES.stream()
                .filter(profile -> profile.inferenceProfileId().startsWith("global.")).toList();
        assertFalse(globalProfiles.isEmpty());
        for (BedrockModelCatalog.InferenceProfile profile : globalProfiles) {
            for (String region : profile.routes().keySet()) {
                String partition = AwsRegions.partitionFor(region);
                String model = "foundation-model/" + profile.modelId();
                assertEquals(List.of(
                                new AwsArnUtils.Arn(partition, "bedrock", region, ACCOUNT,
                                        "inference-profile/" + profile.inferenceProfileId()).toString(),
                                AwsArnUtils.Arn.global(partition, "bedrock", "", model).toString(),
                                AwsArnUtils.Arn.of("bedrock", region, "", model).toString()),
                        service.inferenceTargetArns(profile.inferenceProfileId(), region),
                        profile.inferenceProfileId() + " from " + region);
            }
        }
    }

    @Test
    void theRuntimeFindsAProfileOnlyWhereIamExpandsIt() {
        ApplicationInferenceProfile created = service.createApplicationInferenceProfile(
                "runtime", null, MODEL_ARN, Map.of(), REGION);
        String arn = created.getInferenceProfileArn();
        BedrockService otherAccount = serviceFor("000000000001");

        assertEquals(List.of(MODEL_ARN),
                service.findApplicationInferenceProfile(arn, REGION).orElseThrow().getModels());
        assertEquals(List.of(arn, MODEL_ARN), service.inferenceTargetArns(arn, REGION));
        assertTrue(service.findApplicationInferenceProfile(arn, "us-west-2").isEmpty());
        assertEquals(List.of(arn), service.inferenceTargetArns(arn, "us-west-2"));
        assertTrue(otherAccount.findApplicationInferenceProfile(arn, REGION).isEmpty());
        assertEquals(List.of(arn), otherAccount.inferenceTargetArns(arn, REGION));
        assertTrue(service.findApplicationInferenceProfile(arn + "x", REGION).isEmpty());
    }

    @Test
    void deleteRemovesTheProfileAndCannotDeleteSystemProfiles() {
        ApplicationInferenceProfile created = service.createApplicationInferenceProfile(
                "to delete", null, MODEL_ARN, Map.of(), REGION);
        service.deleteApplicationInferenceProfile(created.getInferenceProfileArn(), REGION);
        assertEquals("ResourceNotFoundException", assertThrows(AwsException.class,
                () -> service.getInferenceProfile(created.getInferenceProfileId(), REGION)).getErrorCode());
        assertEquals("ResourceNotFoundException", assertThrows(AwsException.class,
                () -> service.deleteApplicationInferenceProfile(SYSTEM_PROFILE_ARN, REGION)).getErrorCode());
    }

    @Test
    void profilesAreIsolatedByAccountAndRegion() {
        ApplicationInferenceProfile created = service.createApplicationInferenceProfile(
                "private", null, MODEL_ARN, Map.of(), REGION);
        BedrockService otherAccount = serviceFor("000000000001");

        assertTrue(otherAccount.listInferenceProfiles("APPLICATION", null, null, REGION).items().isEmpty());
        assertEquals("ResourceNotFoundException", assertThrows(AwsException.class,
                () -> otherAccount.getInferenceProfile(created.getInferenceProfileId(), REGION)).getErrorCode());
        assertEquals("AccessDeniedException", assertThrows(AwsException.class,
                () -> otherAccount.getInferenceProfile(created.getInferenceProfileArn(), REGION)).getErrorCode());
        assertTrue(service.listInferenceProfiles("APPLICATION", null, null, "us-west-2").items().isEmpty());
        assertEquals("ResourceNotFoundException", assertThrows(AwsException.class,
                () -> service.getInferenceProfile(created.getInferenceProfileArn(), "us-west-2")).getErrorCode());
    }

    @Test
    void sourceAndDuplicateNameValidationLeaveStorageUnchanged() {
        for (String invalidSource : List.of("not-an-arn",
                "arn:aws:bedrock:eu-west-1::foundation-model/amazon.nova-micro-v1:0",
                "arn:aws:bedrock:us-east-1:" + ACCOUNT + ":application-inference-profile/other")) {
            assertEquals("ValidationException", assertThrows(AwsException.class,
                    () -> service.createApplicationInferenceProfile(
                            "bad source", null, invalidSource, Map.of(), REGION)).getErrorCode());
        }
        assertTrue(service.listInferenceProfiles("APPLICATION", null, null, REGION).items().isEmpty());
        service.createApplicationInferenceProfile("taken", null, MODEL_ARN, Map.of(), REGION);
        assertEquals("ConflictException", assertThrows(AwsException.class,
                () -> service.createApplicationInferenceProfile("taken", null, MODEL_ARN, Map.of(), REGION))
                .getErrorCode());
    }

    @Test
    void idempotencyTokenReturnsTheOriginalProfile() {
        ApplicationInferenceProfile created = service.createApplicationInferenceProfile(
                "first", null, MODEL_ARN, Map.of(), "same-token", REGION);
        ApplicationInferenceProfile replay = service.createApplicationInferenceProfile(
                "changed", "changed", "invalid source", Map.of("other", "value"), "same-token", REGION);

        assertEquals(created.getInferenceProfileArn(), replay.getInferenceProfileArn());
        assertEquals("first", replay.getInferenceProfileName());
        assertEquals(1, service.listInferenceProfiles("APPLICATION", null, null, REGION).items().size());
        assertFalse(service.listTags(created.getInferenceProfileArn(), REGION).containsKey("other"));
    }
}
