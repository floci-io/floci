package io.floci.aws.services.bedrock;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.bedrock.model.ApplicationInferenceProfile;
import io.floci.aws.services.kms.KmsService;
import io.floci.core.storage.InMemoryStorage;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;

class BedrockStoredResourceArnsTest {

    private static final String REGION = "us-east-1";
    private static final String ACCOUNT = "123456789012";
    private static final String MEMBER = "inferenceProfileIdentifier";

    private final RegionResolver regionResolver = new RegionResolver(REGION, ACCOUNT);
    private final BedrockService service = new BedrockService(new InMemoryStorage<>(), new InMemoryStorage<>(),
            new InMemoryStorage<String, ApplicationInferenceProfile>(), new InMemoryStorage<>(), regionResolver,
            JacksonConfig.jsonMapper(), mock(KmsService.class));
    private final BedrockStoredResourceArns stored = new BedrockStoredResourceArns(service, regionResolver);

    @Test
    void aSystemProfileIdNamesTheInferenceProfileOfThatIdInTheRequestsRegion() {
        assertEquals(List.of(regionResolver.buildArn("bedrock", REGION, "inference-profile/us.amazon.nova-micro-v1:0")),
                stored.through(MEMBER, "us.amazon.nova-micro-v1:0", REGION));
        assertEquals(List.of(regionResolver.buildArn("bedrock", "us-west-2",
                        "inference-profile/us.amazon.nova-micro-v1:0")),
                stored.through(MEMBER, "us.amazon.nova-micro-v1:0", "us-west-2"));
    }

    @Test
    void anApplicationProfileIdNamesThatApplicationInferenceProfile() {
        ApplicationInferenceProfile created = service.createApplicationInferenceProfile("app", null,
                service.foundationModelArn("amazon.nova-micro-v1:0", REGION), Map.of(), REGION);
        assertEquals(List.of(created.getInferenceProfileArn()),
                stored.through(MEMBER, created.getInferenceProfileId(), REGION));
    }

    @Test
    void anArnNamesItself() {
        ApplicationInferenceProfile created = service.createApplicationInferenceProfile("app", null,
                service.foundationModelArn("amazon.nova-micro-v1:0", REGION), Map.of(), REGION);
        assertEquals(List.of(created.getInferenceProfileArn()),
                stored.through(MEMBER, created.getInferenceProfileArn(), REGION));
        String system = regionResolver.buildArn("bedrock", REGION, "inference-profile/us.amazon.nova-micro-v1:0");
        assertEquals(List.of(system), stored.through(MEMBER, system, REGION));
    }

    @Test
    void theProfileIdentifierNamesTheProfileAloneNotTheModelsItRoutesTo() {
        String profile = regionResolver.buildArn("bedrock", REGION, "inference-profile/us.amazon.nova-micro-v1:0");
        assertEquals(List.of(profile), stored.through(MEMBER, "us.amazon.nova-micro-v1:0", REGION));
        assertEquals(profile, stored.through("modelId", "us.amazon.nova-micro-v1:0", REGION).get(0));
        assertEquals(List.of(), stored.through("other", "us.amazon.nova-micro-v1:0", REGION));
    }
}
