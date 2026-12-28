package io.floci.aws.services.wafv2;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.wafv2.model.ApiKey;
import io.floci.aws.testing.MutableClock;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class WafV2ApiKeyServiceTest {

    private static final String ACCOUNT = "000000000000";
    private static final String REGIONAL = "REGIONAL";
    private static final String NONEXISTENT =
            "AWS WAF couldn\u2019t perform the operation because your resource doesn\u2019t exist.";
    private static final String LIMIT_EXCEEDED =
            "AWS WAF couldn\u2019t perform the operation because you exceeded your resource limit ";

    private final WafV2ApiKeyService service = service();

    @Test
    void aDomainSetHasOneKeyWhateverItsOrder() {
        ApiKey created = service.create(REGIONAL, List.of("b.example.com", "a.example.com"));

        assertEquals(List.of("a.example.com", "b.example.com"), created.tokenDomains());
        assertEquals(created, service.create(REGIONAL, List.of("a.example.com", "b.example.com", "a.example.com")));
        ApiKey other = service.create(REGIONAL, List.of("a.example.com"));
        assertNotEquals(created.key(), other.key());
        assertEquals(List.of(created, other), service.list(REGIONAL));
        assertEquals(List.of(), service.list("CLOUDFRONT"));
    }

    @Test
    void aDeletedKeyIsMissingAndAnUnissuedOneIsUnreadable() {
        String key = service.create(REGIONAL, List.of("example.com")).key();
        assertTrue(key.matches("[A-Za-z0-9+/=]+_[0-9]+_[0-9]+"), key);
        String altered = (key.charAt(0) == 'A' ? "B" : "A") + key.substring(1);

        assertRefused("WAFInvalidParameterException",
                "Error reason: Your request in not valid., field: null, parameter: " + altered,
                () -> service.get(REGIONAL, altered));
        String shorter = key.substring(4);
        assertUnreadable(shorter, () -> service.get(REGIONAL, shorter));
        String bare = key.substring(0, key.indexOf('_'));
        assertUnreadable(bare, () -> service.get(REGIONAL, bare));
        assertUnreadable("not-a-key", () -> service.delete(REGIONAL, "not-a-key"));
        assertRefused("WAFNonexistentItemException", NONEXISTENT, () -> service.get("CLOUDFRONT", key));
        service.delete(REGIONAL, key);
        assertRefused("WAFNonexistentItemException", NONEXISTENT, () -> service.get(REGIONAL, key));
        assertRefused("WAFNonexistentItemException", NONEXISTENT, () -> service.delete(REGIONAL, key));
        assertNotEquals(key, service.create(REGIONAL, List.of("example.com")).key());
    }

    @Test
    void createRefusesTooManyOrTooLongDomainsAndAPath() {
        List<String> five = List.of("a.com", "b.com", "c.com", "d.com", "e.com");
        assertEquals(five, service.create(REGIONAL, five).tokenDomains());

        assertRefused("WAFLimitsExceededException", LIMIT_EXCEEDED + "NUM_TOKEN_DOMAINS_IN_API_KEY",
                () -> service.create(REGIONAL, List.of("a.com", "b.com", "c.com", "d.com", "e.com", "f.com")));
        assertRefused("WAFLimitsExceededException", LIMIT_EXCEEDED + "API_KEY_KMS_DATA_BYTES_LENGTH",
                () -> service.create(REGIONAL, List.of("a".repeat(249) + ".com")));
        AwsException path = assertRefused("WAFInvalidParameterException", "Error reason: The parameter contains "
                + "formatting that is not valid., field: TOKEN_DOMAIN, parameter: example.com/login",
                () -> service.create(REGIONAL, List.of("example.com/login")));
        assertEquals(Map.of("Field", "TOKEN_DOMAIN", "Parameter", "example.com/login",
                "Reason", "The parameter contains formatting that is not valid."), path.getExtendedData());
        assertEquals(1, service.list(REGIONAL).size());
    }

    @Test
    void theIntegrationUrlStaysTheSameForAnAccountAndRegion() {
        String url = service.applicationIntegrationUrl(REGIONAL);

        assertTrue(url.matches("https://([0-9a-f]{12})\\.eu-west-1\\.captcha-sdk\\.awswaf\\.com/\\1/"), url);
        assertEquals(url, service().applicationIntegrationUrl(REGIONAL));
        assertTrue(service.applicationIntegrationUrl("CLOUDFRONT").contains(".us-east-1."));
    }

    private static void assertUnreadable(String key, Executable call) {
        assertRefused("WAFInvalidParameterException", "Error reason: The parameter contains formatting that is not "
                + "valid., field: null, parameter: " + key, call);
    }

    private static AwsException assertRefused(String code, String message, Executable call) {
        AwsException refused = assertThrows(AwsException.class, call);
        assertEquals(code, refused.getErrorCode());
        assertEquals(message, refused.getMessage());
        return refused;
    }

    private static WafV2ApiKeyService service() {
        StorageFactory storageFactory = mock(StorageFactory.class);
        when(storageFactory.create(anyString(), anyString(), any()))
                .thenAnswer(invocation -> AccountAwareStorageBackend.inMemory(ACCOUNT));
        RegionResolver regionResolver = new RegionResolver("eu-west-1", ACCOUNT);
        return new WafV2ApiKeyService(storageFactory,
                new WafV2Service(storageFactory, regionResolver, JacksonConfig.jsonMapper()), regionResolver,
                new MutableClock());
    }
}
