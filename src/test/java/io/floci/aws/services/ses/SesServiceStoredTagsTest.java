package io.floci.aws.services.ses;

import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.InMemoryStorage;
import io.floci.aws.services.ses.model.ConfigurationSet;
import io.floci.aws.services.ses.model.Tag;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;

/**
 * IAM reads the tags SES keeps on a resource by its ARN, in the ARN's account and Region, as a copy; an ARN of another
 * account or Region, with no Region, of a kind SES does not tag, or naming nothing it holds has none.
 */
class SesServiceStoredTagsTest {

    private static final String ARN = "arn:aws:ses:us-east-1:000000000000:configuration-set/tagged";

    @Test
    void storedTagsReadTheResourceTheArnNames() {
        SesService service = SesServiceTestBuilder.create().build();
        ConfigurationSet set = new ConfigurationSet("tagged");
        set.setTags(List.of(new Tag("team", "blue")));
        service.createConfigurationSet(set, "us-east-1");

        assertEquals(Map.of("team", "blue"), service.storedTags(ARN));
        service.storedTags(ARN).put("forged", "yes");
        assertEquals(Map.of("team", "blue"), service.storedTags(ARN));
        assertEquals(Map.of(), service.storedTags(ARN.replace("us-east-1", "eu-west-1")));
        assertEquals(Map.of(), service.storedTags(ARN.replace("us-east-1", "")));
        assertEquals(Map.of(), service.storedTags(ARN.replace("000000000000", "111122223333")));
        assertEquals(Map.of(), service.storedTags(ARN.replace("configuration-set/", "mailmanager-archive/")));
        assertEquals(Map.of(), service.storedTags(ARN + "-missing"));
        assertEquals(Map.of(), service.storedTags("not-an-arn"));
    }

    /**
     * A configuration set stored before keys carried the account is the default account's: its tags are read for that
     * account alone, and in place, so a request naming it from another account, allowed or not, moves nothing.
     */
    @Test
    void aLegacyEntryIsReadInPlaceAndOnlyForItsOwner() {
        InMemoryStorage<String, ConfigurationSet> raw = new InMemoryStorage<>();
        ConfigurationSet legacy = new ConfigurationSet("legacy");
        legacy.setTags(List.of(new Tag("team", "blue")));
        raw.put("configSet::us-east-1::legacy", legacy);
        SesConfigurationSetService sets = new SesConfigurationSetService(
                new AccountAwareStorageBackend<>(raw, null, "000000000000"), mock(SesEventPublisher.class),
                new RegionResolver("us-east-1", "000000000000"));

        assertEquals(List.of(), sets.storedTags("legacy", "us-east-1", "111122223333"));
        assertEquals(List.of(new Tag("team", "blue")), sets.storedTags("legacy", "us-east-1", "000000000000"));
        assertEquals(Set.of("configSet::us-east-1::legacy"), raw.keys());
    }
}
