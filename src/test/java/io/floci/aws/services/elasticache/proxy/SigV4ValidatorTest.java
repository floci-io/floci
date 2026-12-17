package io.floci.aws.services.elasticache.proxy;

import io.floci.aws.core.common.auth.IamAuthTokenAuthorizer;
import io.floci.aws.core.common.auth.SigV4RequestValidator;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.testutil.IamServiceTestHelper;
import io.floci.aws.testutil.LogCapture;
import io.floci.aws.testutil.SigV4TokenTestHelper;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class SigV4ValidatorTest {

    @Test
    void validateAcceptsTokenForMatchingReplicationGroup() throws Exception {
        IamService iamService = IamServiceTestHelper.iamServiceWithAccessKey("AKIDCACHE", "secret-cache");

        SigV4Validator validator = new SigV4Validator(iamService, mock(IamAuthTokenAuthorizer.class));
        String token = SigV4TokenTestHelper.createElastiCacheToken(
                "cache-cluster-01",
                "default",
                "AKIDCACHE",
                "secret-cache",
                Instant.now().minusSeconds(60),
                900
        );

        assertTrue(validator.validate(token, "cache-cluster-01", "default"));
        assertTrue(validator.validate(token, "CACHE-CLUSTER-01", "default"));
    }

    @Test
    void validateRejectsTokenForDifferentReplicationGroup() throws Exception {
        IamService iamService = IamServiceTestHelper.iamServiceWithAccessKey("AKIDCACHE", "secret-cache");

        SigV4Validator validator = new SigV4Validator(iamService, mock(IamAuthTokenAuthorizer.class));
        String token = SigV4TokenTestHelper.createElastiCacheToken(
                "cache-cluster-01",
                "default",
                "AKIDCACHE",
                "secret-cache",
                Instant.now().minusSeconds(60),
                900
        );

        assertFalse(validator.validate(token, "other-cluster", "default"));
    }

    @Test
    void validateRejectsTamperedSignature() throws Exception {
        IamService iamService = IamServiceTestHelper.iamServiceWithAccessKey("AKIDCACHE", "secret-cache");

        SigV4Validator validator = new SigV4Validator(iamService, mock(IamAuthTokenAuthorizer.class));
        String validToken = SigV4TokenTestHelper.createElastiCacheToken(
                "cache-cluster-01",
                "default",
                "AKIDCACHE",
                "secret-cache",
                Instant.now().minusSeconds(60),
                900
        );
        String tamperedToken = validToken.replace("User=default", "User=other");

        assertFalse(validator.validate(tamperedToken, "cache-cluster-01", "default"));
    }

    @Test
    void validateAcceptsTokenWhenExpectedGroupIsNull() throws Exception {
        IamService iamService = IamServiceTestHelper.iamServiceWithAccessKey("AKIDCACHE", "secret-cache");

        SigV4Validator validator = new SigV4Validator(iamService, mock(IamAuthTokenAuthorizer.class));
        String token = SigV4TokenTestHelper.createElastiCacheToken(
                "cache-cluster-01",
                "default",
                "AKIDCACHE",
                "secret-cache",
                Instant.now().minusSeconds(60),
                900
        );

        assertTrue(validator.validate(token, null, "default"));
    }

    @Test
    void validateRejectsExpiredToken() throws Exception {
        IamService iamService = IamServiceTestHelper.iamServiceWithAccessKey("AKIDCACHE", "secret-cache");

        SigV4Validator validator = new SigV4Validator(iamService, mock(IamAuthTokenAuthorizer.class));
        String token = SigV4TokenTestHelper.createElastiCacheToken(
                "cache-cluster-01",
                "default",
                "AKIDCACHE",
                "secret-cache",
                Instant.now().minusSeconds(1200),
                900
        );

        assertFalse(validator.validate(token, "cache-cluster-01", "default"));
    }

    @Test
    void validateRejectsTokenWithUnknownAccessKey() throws Exception {
        IamService iamService = IamServiceTestHelper.iamServiceWithAccessKey("AKIDCACHE", "secret-cache");

        SigV4Validator validator = new SigV4Validator(iamService, mock(IamAuthTokenAuthorizer.class));
        String token = SigV4TokenTestHelper.createElastiCacheToken(
                "cache-cluster-01",
                "default",
                "AKIDUNKNOWN",
                "wrong-secret",
                Instant.now().minusSeconds(60),
                900
        );

        assertFalse(validator.validate(token, "cache-cluster-01", "default"));
    }

    /**
     * The proxy validates on its own thread, where the implicit account is the default one. A key
     * held by the account that owns the cache is still found, and one held by another account is
     * not.
     */
    @Test
    void validateFindsTheOwningAccountsKeyOutsideARequest() throws Exception {
        IamService iamService = IamServiceTestHelper.iamServiceWithAccessKeyInAccount(
                "AKIDCACHE", "secret-cache", "111111111111", "000000000000");

        SigV4Validator validator = new SigV4Validator(iamService, mock(IamAuthTokenAuthorizer.class));
        String token = SigV4TokenTestHelper.createElastiCacheToken(
                "cache-cluster-01",
                "default",
                "AKIDCACHE",
                "secret-cache",
                Instant.now().minusSeconds(60),
                900
        );

        assertTrue(validator.validate(token, "cache-cluster-01", "default", "111111111111"));
        assertFalse(validator.validate(token, "cache-cluster-01", "default", "222222222222"));
        assertFalse(validator.validate(token, "cache-cluster-01", "default", "000000000000"));
    }

    /**
     * A bare 12-digit access key ID that isn't registered in IAM must be rejected like any
     * other unknown key, not resolved to the well-known "test" secret. That fallback would let
     * a client forge an IAM-auth token for any account number, signed with the public "test"
     * secret, and authenticate as any matching cache user — a bypass of ElastiCache IAM
     * authentication, which is only consulted when a caller has explicitly opted into it.
     */
    @Test
    void validateRejectsUnregisteredNumericAccessKeyId() throws Exception {
        IamService iamService = IamServiceTestHelper.iamServiceWithAccessKey("AKIDCACHE", "secret-cache");

        SigV4Validator validator = new SigV4Validator(iamService, mock(IamAuthTokenAuthorizer.class));
        String token = SigV4TokenTestHelper.createElastiCacheToken(
                "cache-cluster-01",
                "default",
                "123456789012",
                "test",
                Instant.now().minusSeconds(60),
                900
        );

        assertFalse(validator.validate(token, "cache-cluster-01", "default"));
    }

    @Test
    void validateRejectsTokenForWrongUser() throws Exception {
        IamService iamService = IamServiceTestHelper.iamServiceWithAccessKey("AKIDCACHE", "secret-cache");

        SigV4Validator validator = new SigV4Validator(iamService, mock(IamAuthTokenAuthorizer.class));
        String token = SigV4TokenTestHelper.createElastiCacheToken(
                "cache-cluster-01",
                "default",
                "AKIDCACHE",
                "secret-cache",
                Instant.now().minusSeconds(60),
                900
        );

        assertFalse(validator.validate(token, "cache-cluster-01", "attacker"),
                "Token signed for 'default' must be rejected when client authenticates as 'attacker'");
    }

    @Test
    void validateAcceptsTokenWhenExpectedUsernameIsNull() throws Exception {
        IamService iamService = IamServiceTestHelper.iamServiceWithAccessKey("AKIDCACHE", "secret-cache");

        SigV4Validator validator = new SigV4Validator(iamService, mock(IamAuthTokenAuthorizer.class));
        String token = SigV4TokenTestHelper.createElastiCacheToken(
                "cache-cluster-01",
                "default",
                "AKIDCACHE",
                "secret-cache",
                Instant.now().minusSeconds(60),
                900
        );

        assertTrue(validator.validate(token, "cache-cluster-01", null),
                "Null expectedUsername should skip the user identity check");
    }

    @Test
    void validateAcceptsTokenWithUrlEncodedUser() throws Exception {
        IamService iamService = IamServiceTestHelper.iamServiceWithAccessKey("AKIDCACHE", "secret-cache");

        SigV4Validator validator = new SigV4Validator(iamService, mock(IamAuthTokenAuthorizer.class));
        // Username with characters that require URL encoding exercises the
        // encoding path independently of the validator's decode logic
        String token = SigV4TokenTestHelper.createElastiCacheToken(
                "cache-cluster-01",
                "user+name@domain.com",
                "AKIDCACHE",
                "secret-cache",
                Instant.now().minusSeconds(60),
                900
        );

        assertTrue(validator.validate(token, "cache-cluster-01", "user+name@domain.com"));
    }

    @Test
    void validateRejectsTokenMissingActionParameter() throws Exception {
        IamService iamService = IamServiceTestHelper.iamServiceWithAccessKey("AKIDCACHE", "secret-cache");

        SigV4Validator validator = new SigV4Validator(iamService, mock(IamAuthTokenAuthorizer.class));
        String validToken = SigV4TokenTestHelper.createElastiCacheToken(
                "cache-cluster-01",
                "default",
                "AKIDCACHE",
                "secret-cache",
                Instant.now().minusSeconds(60),
                900
        );
        String withoutAction = validToken.replaceFirst("Action=connect&", "");

        assertFalse(validator.validate(withoutAction, "cache-cluster-01", "default"));
    }

    @Test
    void validateRejectsTokenMissingSignatureParameter() throws Exception {
        IamService iamService = IamServiceTestHelper.iamServiceWithAccessKey("AKIDCACHE", "secret-cache");

        SigV4Validator validator = new SigV4Validator(iamService, mock(IamAuthTokenAuthorizer.class));
        String validToken = SigV4TokenTestHelper.createElastiCacheToken(
                "cache-cluster-01",
                "default",
                "AKIDCACHE",
                "secret-cache",
                Instant.now().minusSeconds(60),
                900
        );
        String withoutSignature = validToken.replaceFirst("&X-Amz-Signature=[0-9a-f]+", "");

        assertFalse(validator.validate(withoutSignature, "cache-cluster-01", "default"));
    }

    @Test
    void validateAcceptsTokenSignedWithStsSessionCredentials() throws Exception {
        String accessKeyId = "ASIAIOSFODNN7EXAMPLE";
        String secretAccessKey = "sts-generated-secret-key";
        IamService iamService = IamServiceTestHelper.iamServiceWithSessionCredential(accessKeyId, secretAccessKey);
        SigV4Validator validator = new SigV4Validator(iamService, mock(IamAuthTokenAuthorizer.class));

        String token = SigV4TokenTestHelper.createElastiCacheToken(
                "cache-cluster-01", "default", accessKeyId, secretAccessKey,
                Instant.now().minusSeconds(60), 900, "session-token");

        assertTrue(validator.validate(token, "cache-cluster-01", "default"));
        assertTrue(validator.validate(token, "cache-cluster-01", "default", "111111111111"),
                "A session is found whichever account issued it, with or without an owner to check");
    }

    /** A Lambda execution role's session token carries {@code +}, {@code /} and {@code =}. */
    @Test
    void validateAcceptsTokenSignedWithLambdaSessionCredentials() throws Exception {
        String accessKeyId = "ASIAIOSFODNN7EXAMPLE";
        String secretAccessKey = "lambda+session/secret";
        String sessionToken = "IQoJb3JpZ2luX2VjEJr+abc/def+ghi/jkl==";
        IamService iamService = IamServiceTestHelper.iamServiceWithSessionCredential(
                accessKeyId, secretAccessKey, sessionToken, Instant.now().plusSeconds(3600));
        SigV4Validator validator = new SigV4Validator(iamService, mock(IamAuthTokenAuthorizer.class));

        String token = SigV4TokenTestHelper.createElastiCacheToken(
                "cache-cluster-01", "default", accessKeyId, secretAccessKey,
                Instant.now().minusSeconds(60), 900, sessionToken);

        assertTrue(validator.validate(token, "cache-cluster-01", "default"));
        assertFalse(validator.validate(token.replace("%2B", "%20"), "cache-cluster-01", "default"),
                "a token whose session token reads a space where the issued one has a + is another token");
    }

    @Test
    void validateRejectsStsCredentialWithoutIssuedSessionToken() throws Exception {
        String accessKeyId = "ASIAIOSFODNN7EXAMPLE";
        String secretAccessKey = "sts-generated-secret-key";
        IamService iamService = IamServiceTestHelper.iamServiceWithSessionCredential(accessKeyId, secretAccessKey);
        SigV4Validator validator = new SigV4Validator(iamService, mock(IamAuthTokenAuthorizer.class));

        String token = SigV4TokenTestHelper.createElastiCacheToken(
                "cache-cluster-01", "default", accessKeyId, secretAccessKey,
                Instant.now().minusSeconds(60), 900);

        assertFalse(validator.validate(token, "cache-cluster-01", "default"));
    }

    @Test
    void validateRejectsStsCredentialWithMismatchedSessionToken() throws Exception {
        String accessKeyId = "ASIAIOSFODNN7EXAMPLE";
        String secretAccessKey = "sts-generated-secret-key";
        IamService iamService = IamServiceTestHelper.iamServiceWithSessionCredential(accessKeyId, secretAccessKey);
        SigV4Validator validator = new SigV4Validator(iamService, mock(IamAuthTokenAuthorizer.class));

        String token = SigV4TokenTestHelper.createElastiCacheToken(
                "cache-cluster-01", "default", accessKeyId, secretAccessKey,
                Instant.now().minusSeconds(60), 900, "wrong-session-token");

        assertFalse(validator.validate(token, "cache-cluster-01", "default"));
    }

    @Test
    void validateRejectsExpiredStsCredentialEvenWithMatchingSessionToken() throws Exception {
        String accessKeyId = "ASIAIOSFODNN7EXAMPLE";
        String secretAccessKey = "sts-generated-secret-key";
        IamService iamService = IamServiceTestHelper.iamServiceWithSessionCredential(
                accessKeyId, secretAccessKey, "session-token", Instant.now().minusSeconds(1));
        SigV4Validator validator = new SigV4Validator(iamService, mock(IamAuthTokenAuthorizer.class));

        String token = SigV4TokenTestHelper.createElastiCacheToken(
                "cache-cluster-01", "default", accessKeyId, secretAccessKey,
                Instant.now().minusSeconds(60), 900, "session-token");

        assertFalse(validator.validate(token, "cache-cluster-01", "default"));
    }

    @Test
    void validateRejectsTokenSelfSignedWithUnregisteredAccessKeyAsSecret() throws Exception {
        // Only "AKIDCACHE" is registered; the attacker picks an arbitrary, unregistered
        // access key and signs using that same access key as the secret. If the validator
        // ever falls back to accessKeyId as the signing secret for unknown keys, this forged
        // token would be accepted for any cluster/user the attacker chooses.
        IamService iamService = IamServiceTestHelper.iamServiceWithAccessKey("AKIDCACHE", "secret-cache");

        SigV4Validator validator = new SigV4Validator(iamService, mock(IamAuthTokenAuthorizer.class));
        String forgedAccessKeyId = "AKIDFORGEDBYATTACKER";
        String token = SigV4TokenTestHelper.createElastiCacheToken(
                "cache-cluster-01",
                "default",
                forgedAccessKeyId,
                forgedAccessKeyId,
                Instant.now().minusSeconds(60),
                900
        );

        assertFalse(validator.validate(token, "cache-cluster-01", "default"),
                "A token self-signed with secret == accessKeyId for an unregistered access key "
                        + "must never validate; unregistered keys must fail closed");
    }

    @Test
    void validateRejectsTokenMissingUserParameterWhenUsernameExpected() throws Exception {
        // A validly-signed token that simply never includes User as a query param (the
        // attacker controls exactly what they sign) must not bypass the expectedUsername
        // identity check just because User is absent.
        IamService iamService = IamServiceTestHelper.iamServiceWithAccessKey("AKIDCACHE", "secret-cache");

        SigV4Validator validator = new SigV4Validator(iamService, mock(IamAuthTokenAuthorizer.class));
        String token = SigV4TokenTestHelper.createElastiCacheTokenWithoutUser(
                "cache-cluster-01",
                "AKIDCACHE",
                "secret-cache",
                Instant.now().minusSeconds(60),
                900
        );

        assertFalse(validator.validate(token, "cache-cluster-01", "default"),
                "Omitting User from the token must not bypass the expectedUsername identity check");
    }

    @Test
    void validateAcceptsWellKnownLocalDevCredentialEvenWhenNotRegisteredInIam() throws Exception {
        // AwsBasicCredentials.create("test", "test") is the default local-dev credential used
        // pervasively by SDK clients against this emulator (RDS, S3, etc. compat tests). It must
        // keep working even though it is never registered in IamService -- this is the same
        // "test"/"test" convenience already honored by S3Service/PreSignedUrlFilter, carved out
        // explicitly rather than via the removed generic unregistered-key fallback.
        IamService iamService = IamServiceTestHelper.iamServiceWithAccessKey("AKIDCACHE", "secret-cache");

        SigV4Validator validator = new SigV4Validator(iamService, mock(IamAuthTokenAuthorizer.class));
        String token = SigV4TokenTestHelper.createElastiCacheToken(
                "cache-cluster-01",
                "default",
                "test",
                "test",
                Instant.now().minusSeconds(60),
                900
        );

        assertTrue(validator.validate(token, "cache-cluster-01", "default"),
                "The well-known \"test\"/\"test\" local-dev credential pair must still validate");
    }

    /**
     * The access key ID comes straight from the token's credential scope and is logged when no
     * such key is registered, so one carrying line breaks or a bidi override must not be able to
     * forge or reorder the debug log this validation writes.
     */
    @Test
    void unknownAccessKeyLogStripsLineBreaksAndFormatCharacters() throws Exception {
        IamService iamService = IamServiceTestHelper.iamServiceWithAccessKey("AKIDCACHE", "secret-cache");
        SigV4Validator validator = new SigV4Validator(iamService, mock(IamAuthTokenAuthorizer.class));
        String token = SigV4TokenTestHelper.createElastiCacheToken(
                "cache-cluster-01", "default", "AKID\r\nINJECTED\u2028\u202ELINE", "wrong-secret",
                Instant.now().minusSeconds(60), 900);

        List<String> messages = logged(SigV4RequestValidator.class,
                () -> assertFalse(validator.validate(token, "cache-cluster-01", "default")));

        assertEquals(List.of("IAM token references unregistered access key=AKIDINJECTEDLINE"), messages);
    }

    /**
     * A token that does not parse as a URI is quoted whole in the parser's own message, line
     * breaks included, so only the exception's class is logged.
     */
    @Test
    void unparseableTokenLogCarriesOnlyTheExceptionClass() {
        SigV4Validator validator = new SigV4Validator(
                IamServiceTestHelper.iamServiceWithAccessKey("AKIDCACHE", "secret-cache"),
                mock(IamAuthTokenAuthorizer.class));

        List<String> messages = logged(SigV4Validator.class,
                () -> assertFalse(validator.validate("cache-cluster-01\r\nFORGED/?Action=connect",
                        "cache-cluster-01", "default")));

        assertEquals(1, messages.size(), "expected one validation error, got: " + messages);
        assertTrue(messages.get(0).startsWith("IAM token validation error: "), messages.get(0));
        // Only the exception's class is logged: the parser's message quotes the token, so no line break of it can land
        // in the log and neither can any other part of it.
        assertEquals("IAM token validation error: IllegalArgumentException", messages.get(0));
    }

    /** The token's own {@code User} is logged when it is not the one that authenticated. */
    @Test
    void userMismatchLogStripsLineBreaksFromTheTokensUser() throws Exception {
        IamService iamService = IamServiceTestHelper.iamServiceWithAccessKey("AKIDCACHE", "secret-cache");
        SigV4Validator validator = new SigV4Validator(iamService, mock(IamAuthTokenAuthorizer.class));
        String token = SigV4TokenTestHelper.createElastiCacheToken(
                "cache-cluster-01", "alice\r\nFORGED\u202E", "AKIDCACHE", "secret-cache",
                Instant.now().minusSeconds(60), 900);

        List<String> messages = logged(SigV4RequestValidator.class,
                () -> assertFalse(validator.validate(token, "cache-cluster-01", "default")));

        assertEquals(List.of("IAM token User mismatch: expected=default, got=aliceFORGED"), messages);
    }

    /**
     * Whether the token's signer may connect is the authorizer's call, made on the token's own query string and the
     * connection's address.
     */
    @Test
    void authorizesAsksTheAuthorizerAboutTheTokensQuery() throws Exception {
        IamService iamService = IamServiceTestHelper.iamServiceWithAccessKey("AKIDCACHE", "secret-cache");
        IamAuthTokenAuthorizer authorizer = mock(IamAuthTokenAuthorizer.class);
        SigV4Validator validator = new SigV4Validator(iamService, authorizer);
        String token = SigV4TokenTestHelper.createElastiCacheToken(
                "cache-cluster-01", "default", "AKIDCACHE", "secret-cache", Instant.now().minusSeconds(60), 900);
        List<String> resources = List.of("arn:aws:elasticache:us-east-1:000000000000:replicationgroup:cache-cluster-01");

        assertFalse(validator.authorizes(token, resources, "203.0.113.7"));
        when(authorizer.allows(token.substring(token.indexOf('?') + 1), resources, "203.0.113.7")).thenReturn(true);
        assertTrue(validator.authorizes(token, resources, "203.0.113.7"));
        assertFalse(validator.authorizes("cache cluster/?bad", resources, "203.0.113.7"),
                "a token that is no URL is refused");
    }

    /**
     * A token signs in when it is valid for the cache and user and its signer may connect; the authorizer is never asked
     * about a token that is not valid for them.
     */
    @Test
    void admitsAValidTokenWhoseSignerMayConnect() throws Exception {
        IamService iamService = IamServiceTestHelper.iamServiceWithAccessKey("AKIDCACHE", "secret-cache");
        IamAuthTokenAuthorizer authorizer = mock(IamAuthTokenAuthorizer.class);
        SigV4Validator validator = new SigV4Validator(iamService, authorizer);
        String token = SigV4TokenTestHelper.createElastiCacheToken(
                "cache-cluster-01", "default", "AKIDCACHE", "secret-cache", Instant.now().minusSeconds(60), 900);
        List<String> resources = List.of("arn:aws:elasticache:us-east-1:000000000000:replicationgroup:cache-cluster-01");
        when(authorizer.allows(token.substring(token.indexOf('?') + 1), resources, "203.0.113.7")).thenReturn(true);

        assertTrue(validator.admits(token, "cache-cluster-01", "default", null, resources, "203.0.113.7"));
        assertFalse(validator.admits(token, "other-cluster", "default", null, resources, "203.0.113.7"));
        verify(authorizer, times(1)).allows(any(), any(), any());
    }

    private static List<String> logged(Class<?> source, Runnable action) {
        return LogCapture.captureFromThisThread(source, action).stream()
                .map(LogCapture::formatted)
                .toList();
    }
}
