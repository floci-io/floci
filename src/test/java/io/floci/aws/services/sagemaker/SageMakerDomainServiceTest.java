package io.floci.aws.services.sagemaker;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.sagemaker.model.SageMakerDomainEntities.DomainResource;
import io.floci.aws.services.sagemaker.model.SageMakerDomainEntities.UserProfileResource;
import io.floci.core.storage.InMemoryStorage;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class SageMakerDomainServiceTest {

    private static final String REGION = "us-east-1";

    @Test
    void listUserProfilesKeepsItsSortPositionWhenAnchorIsUpdated() throws Exception {
        AtomicLong now = new AtomicLong(1_000);
        Clock clock = mock(Clock.class);
        when(clock.millis()).thenAnswer(ignored -> now.get());
        ObjectMapper mapper = JacksonConfig.jsonMapper();
        SageMakerDomainService service = new SageMakerDomainService(
                new InMemoryStorage<String, DomainResource>(),
                new InMemoryStorage<String, UserProfileResource>(),
                new RegionResolver(REGION, "000000000000"), mapper, clock);
        String domainId = service.createDomain(mapper.readTree("""
                {"DomainName":"cursor-domain","AuthMode":"IAM","DefaultUserSettings":{}}
                """), REGION).path("DomainId").asText();
        List<String> profiles = new ArrayList<>();
        for (int i = 0; i < 3; i++) {
            now.addAndGet(1_000);
            String name = "cursor-user-" + i;
            service.createUserProfile(mapper.readTree("""
                    {"DomainId":"%s","UserProfileName":"%s"}
                    """.formatted(domainId, name)), REGION);
            profiles.add(name);
        }

        ObjectNode first = service.listUserProfiles(mapper.readTree("""
                {"DomainIdEquals":"%s","SortBy":"LastModifiedTime","SortOrder":"Ascending","MaxResults":1}
                """.formatted(domainId)), REGION);
        assertEquals(profiles.getFirst(), first.path("UserProfiles").get(0).path("UserProfileName").asText());
        String token = first.path("NextToken").asText();
        now.addAndGet(1_000);
        service.updateUserProfile(mapper.readTree("""
                {"DomainId":"%s","UserProfileName":"%s","UserSettings":{}}
                """.formatted(domainId, profiles.getFirst())), REGION);

        ObjectNode next = service.listUserProfiles(mapper.readTree("""
                {"DomainIdEquals":"%s","SortBy":"LastModifiedTime","SortOrder":"Ascending",
                 "MaxResults":1,"NextToken":"%s"}
                """.formatted(domainId, token)), REGION);
        assertEquals(profiles.get(1), next.path("UserProfiles").get(0).path("UserProfileName").asText());

        AwsException invalidSort = assertThrows(AwsException.class,
                () -> service.listUserProfiles(mapper.readTree("{\"SortBy\":\"Name\"}"), REGION));
        assertEquals("ValidationException", invalidSort.getErrorCode());
        assertEquals("1 validation error detected: Value 'Name' at 'sortBy' failed to satisfy constraint: "
                + "Member must satisfy enum value set: [CreationTime, LastModifiedTime]", invalidSort.getMessage());
    }
}
