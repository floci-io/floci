package io.floci.aws.core.common.auth;

import io.floci.aws.services.iam.IamService;
import io.floci.aws.testutil.BedrockApiKeyTokens;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import software.amazon.awssdk.identity.spi.AwsCredentialsIdentity;
import software.amazon.awssdk.identity.spi.AwsSessionCredentialsIdentity;

import java.time.Duration;
import java.time.Instant;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Reads Amazon Bedrock API keys built as AWS's own token generators build them. A short-term key here is signed as
 * the Java generator signs one ({@link BedrockApiKeyTokens}), with the SDK's own signer, so the canonical request
 * Floci rebuilds is checked against the SDK's rather than against itself.
 */
class BedrockApiKeysTest {

    private static final String ACCESS_KEY_ID = "AKIAEXAMPLEBEDROCK01";
    private static final String SECRET = "bedrock-api-key-signing-secret";
    private static final String ACCOUNT = "111122223333";

    private IamService iamService;
    private BedrockApiKeys apiKeys;

    @BeforeEach
    void setUp() {
        iamService = mock(IamService.class);
        when(iamService.findSecretKeyInAnyAccount(anyString(), any())).thenReturn(Optional.empty());
        when(iamService.findSecretKeyInAnyAccount(ACCESS_KEY_ID, null))
                .thenReturn(Optional.of(new IamService.OwnedSecretKey(SECRET, ACCOUNT)));
        when(iamService.findApiKey(anyString(), anyString())).thenReturn(Optional.empty());
        apiKeys = new BedrockApiKeys(iamService);
    }

    @Test
    void aShortTermKeyActsAsTheKeyThatSignedItInItsRegion() {
        BedrockApiKeys.ApiKey key = apiKeys.resolve("Bearer " + shortTermKey(ACCESS_KEY_ID, SECRET, "us-west-2",
                Duration.ofHours(12), Instant.now())).orElseThrow();

        assertTrue(key.shortTerm());
        assertEquals(ACCESS_KEY_ID, key.accessKeyId());
        assertEquals(ACCOUNT, key.keyAccountId());
        assertNull(key.sessionToken());
        assertTrue(key.credential().startsWith(ACCESS_KEY_ID + "/"), key.credential());
        assertTrue(key.credential().endsWith("/us-west-2/bedrock/aws4_request"), key.credential());
    }

    @Test
    void theBearerSchemeIsReadInAnyCase() {
        assertTrue(apiKeys.resolve("bearer " + shortTermKey(ACCESS_KEY_ID, SECRET, "us-east-1",
                Duration.ofHours(1), Instant.now())).isPresent());
    }

    @Test
    void aShortTermKeySignedWithASessionCarriesItsToken() {
        when(iamService.findSecretKeyInAnyAccount("ASIAEXAMPLESESSION01", "session-token"))
                .thenReturn(Optional.of(new IamService.OwnedSecretKey("session-secret", null)));
        String token = BedrockApiKeyTokens.shortTermKey(AwsSessionCredentialsIdentity.create("ASIAEXAMPLESESSION01",
                "session-secret", "session-token"), "us-east-1");

        BedrockApiKeys.ApiKey key = apiKeys.resolve("Bearer " + token).orElseThrow();

        assertEquals("ASIAEXAMPLESESSION01", key.accessKeyId());
        assertEquals("session-token", key.sessionToken());
    }

    @Test
    void aShortTermKeySignedWithAnotherSecretIsRefused() {
        assertFalse(apiKeys.resolve("Bearer " + shortTermKey(ACCESS_KEY_ID, "another-secret", "us-east-1",
                Duration.ofHours(12), Instant.now())).isPresent());
    }

    @Test
    void aShortTermKeyOfAKeyIamDoesNotHoldIsRefused() {
        assertFalse(apiKeys.resolve("Bearer " + shortTermKey("AKIAUNKNOWNBEDROCK01", SECRET, "us-east-1",
                Duration.ofHours(12), Instant.now())).isPresent());
    }

    @Test
    void anExpiredShortTermKeyIsRefused() {
        assertFalse(apiKeys.resolve("Bearer " + shortTermKey(ACCESS_KEY_ID, SECRET, "us-east-1",
                Duration.ofHours(1), Instant.now().minus(Duration.ofHours(2)))).isPresent());
    }

    @Test
    void aFailedKeyLookupIsTheServersFailureAndNotAnUnusableKey() {
        when(iamService.findSecretKeyInAnyAccount(ACCESS_KEY_ID, null))
                .thenThrow(new IllegalStateException("store unavailable"));
        String key = shortTermKey(ACCESS_KEY_ID, SECRET, "us-east-1", Duration.ofHours(12), Instant.now());

        assertThrows(IllegalStateException.class, () -> apiKeys.resolve("Bearer " + key));
    }

    @Test
    void aShortTermKeySignedForAFutureTimeIsRefused() {
        // Without this, a key signed for next year would be usable from now until next year's expiry.
        assertFalse(apiKeys.resolve("Bearer " + shortTermKey(ACCESS_KEY_ID, SECRET, "us-east-1",
                Duration.ofHours(12), Instant.now().plus(Duration.ofDays(365)))).isPresent());
    }

    @Test
    void aShortTermKeySignedWithinTheClockSkewIsServed() {
        assertTrue(apiKeys.resolve("Bearer " + shortTermKey(ACCESS_KEY_ID, SECRET, "us-east-1",
                Duration.ofHours(12), Instant.now().plus(Duration.ofMinutes(10)))).isPresent());
    }

    @Test
    void aShortTermKeyPresignedForLongerThanTwelveHoursIsRefused() {
        // The guide: a short-term key "Lasts up to 12 hours (or the duration of your session, whichever is shorter)".
        assertFalse(apiKeys.resolve("Bearer " + shortTermKey(ACCESS_KEY_ID, SECRET, "us-east-1",
                Duration.ofHours(13), Instant.now())).isPresent());
    }

    @Test
    void aShortTermKeyWithItsSignatureAlteredIsRefused() {
        String url = BedrockApiKeyTokens.decode(shortTermKey(ACCESS_KEY_ID, SECRET, "us-east-1",
                Duration.ofHours(12), Instant.now()));
        int signature = url.indexOf("X-Amz-Signature=") + "X-Amz-Signature=".length();
        String altered = url.substring(0, signature) + (url.charAt(signature) == '0' ? '1' : '0')
                + url.substring(signature + 1);

        assertFalse(apiKeys.resolve("Bearer " + BedrockApiKeyTokens.encode(altered)).isPresent());
    }

    @Test
    void aPresignedUrlOfAnotherActionIsNoApiKey() {
        String url = BedrockApiKeyTokens.decode(shortTermKey(ACCESS_KEY_ID, SECRET, "us-east-1",
                Duration.ofHours(12), Instant.now()));

        assertFalse(apiKeys.resolve("Bearer " + BedrockApiKeyTokens.encode(url.replace("Action=CallWithBearerToken",
                "Action=GetCallerIdentity"))).isPresent());
    }

    @ParameterizedTest
    @ValueSource(strings = {"bedrock-api-key-", "bedrock-api-key-not*base64",
            "bedrock-api-key-c3RzLmFtYXpvbmF3cy5jb20v"})
    void aShortTermPrefixOnSomethingElseIsNoApiKey(String token) {
        assertFalse(apiKeys.resolve("Bearer " + token).isPresent());
    }

    @Test
    void aLongTermKeyActsAsItsCredentialInTheAccountHoldingIt() {
        when(iamService.findApiKey("bedrock.amazonaws.com", "ABSKlong-term-secret"))
                .thenReturn(Optional.of(new IamService.ApiKey("ACCAEXAMPLECREDENTIAL", ACCOUNT)));

        BedrockApiKeys.ApiKey key = apiKeys.resolve("Bearer ABSKlong-term-secret").orElseThrow();

        assertFalse(key.shortTerm());
        assertEquals("ACCAEXAMPLECREDENTIAL", key.accessKeyId());
        assertEquals(ACCOUNT, key.keyAccountId());
        assertNull(key.credential());
    }

    @ParameterizedTest
    @ValueSource(strings = {"Bearer ", "Bearer    ", "Basic dXNlcjpwYXNz", "ABSKlong-term-secret", ""})
    void aHeaderWithoutABearerTokenCarriesNoApiKey(String authorization) {
        assertFalse(apiKeys.resolve(authorization).isPresent());
    }

    @Test
    void aNullHeaderCarriesNoApiKey() {
        assertFalse(apiKeys.resolve(null).isPresent());
        assertFalse(BearerTokens.isBearerToken(null));
    }

    private static String shortTermKey(String accessKeyId, String secret, String region, Duration expiry,
                                       Instant signedAt) {
        return BedrockApiKeyTokens.shortTermKey(AwsCredentialsIdentity.create(accessKeyId, secret), region, expiry,
                signedAt);
    }
}
