package io.floci.aws.services.eks;

import io.floci.aws.core.common.Base64Url;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.testutil.IamServiceTestHelper;
import io.floci.aws.testutil.SigV4TokenTestHelper;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class EksTokenValidatorTest {

    private static final String CLUSTER_NAME = "demo";
    private static final String ACCESS_KEY_ID = "AKIDEKSTEST";
    private static final String SECRET_ACCESS_KEY = "eks-secret-key";

    /** A malformed token is refused without its contents in the log, even at DEBUG. */
    @Test
    void aMalformedTokenIsLoggedWithoutItsContents() throws Exception {
        String secret = "SESSIONTOKENSECRET";
        String request = "https://sts.us-east-1.amazonaws.com/?Action=GetCallerIdentity&X-Amz-Security-Token="
                + secret + " not a URI";
        String token = "k8s-aws-v1." + Base64.getUrlEncoder().withoutPadding()
                .encodeToString(request.getBytes(StandardCharsets.UTF_8));
        List<String> logged = new CopyOnWriteArrayList<>();
        Logger logger = Logger.getLogger(EksTokenValidator.class.getName());
        Level level = logger.getLevel();
        Handler capture = new Handler() {
            @Override
            public void publish(LogRecord record) {
                logged.add(record.getMessage() + " " + Arrays.toString(record.getParameters()));
            }

            @Override
            public void flush() {
            }

            @Override
            public void close() {
            }
        };
        capture.setLevel(Level.ALL);
        logger.setLevel(Level.ALL);
        logger.addHandler(capture);
        try {
            assertFalse(validator().validate(token, CLUSTER_NAME));
        } finally {
            logger.removeHandler(capture);
            logger.setLevel(level);
        }

        assertFalse(logged.isEmpty(), "the refusal is logged");
        assertTrue(logged.stream().noneMatch(line -> line.contains(secret)), logged.toString());
    }

    @Test
    void validateAcceptsSignedGetCallerIdentityRequest() throws Exception {
        EksTokenValidator validator = validator();
        String token = token(CLUSTER_NAME, Instant.now(), 60);

        assertTrue(validator.validate(token, CLUSTER_NAME));
    }

    @Test
    void validateRejectsThePublicLocalCredentialPair() throws Exception {
        EksTokenValidator validator = validator();
        String token = SigV4TokenTestHelper.createEksToken(CLUSTER_NAME, "test", "test", Instant.now(), 60);

        assertFalse(validator.validate(token, CLUSTER_NAME));
    }

    @Test
    void validateRejectsThePublicSeededDeployerCredential() throws Exception {
        String accessKeyId = "floci";
        String secretAccessKey = "floci";
        IamService iamService = IamServiceTestHelper.iamServiceWithAccessKey(accessKeyId, secretAccessKey);
        EksTokenValidator validator = new EksTokenValidator(iamService);
        String token = SigV4TokenTestHelper.createEksToken(
                CLUSTER_NAME, accessKeyId, secretAccessKey, Instant.now(), 60);

        assertFalse(validator.validate(token, CLUSTER_NAME));
    }

    /** The deployer's secret is the public part, so its key is refused whatever ID it was seeded under. */
    @Test
    void validateRejectsTheSeededDeployerCredentialUnderAConfiguredAccessKeyId() throws Exception {
        String accessKeyId = "AKIAFLOCIDEPLOYER001";
        String secretAccessKey = "floci";
        IamService iamService = IamServiceTestHelper.iamServiceWithAccessKey(accessKeyId, secretAccessKey);
        EksTokenValidator validator = new EksTokenValidator(iamService);
        String token = SigV4TokenTestHelper.createEksToken(
                CLUSTER_NAME, accessKeyId, secretAccessKey, Instant.now(), 60);

        assertFalse(validator.validate(token, CLUSTER_NAME));
    }

    /** An access key that holds the deployer's default ID with a secret of its own is no public credential. */
    @Test
    void validateAcceptsAnAccessKeyHoldingTheDeployersDefaultIdWithItsOwnSecret() throws Exception {
        String accessKeyId = "floci";
        String secretAccessKey = "existing-secret";
        IamService iamService = IamServiceTestHelper.iamServiceWithAccessKey(accessKeyId, secretAccessKey);
        EksTokenValidator validator = new EksTokenValidator(iamService);
        String token = SigV4TokenTestHelper.createEksToken(
                CLUSTER_NAME, accessKeyId, secretAccessKey, Instant.now(), 60);

        assertTrue(validator.validate(token, CLUSTER_NAME));
    }

    @Test
    void validateRejectsTamperedSignature() throws Exception {
        EksTokenValidator validator = validator();
        String token = replaceDecodedToken(token(CLUSTER_NAME, Instant.now(), 60),
                "Action=GetCallerIdentity", "Action=GetFederationToken");

        assertFalse(validator.validate(token, CLUSTER_NAME));
    }

    @Test
    void validateAcceptsPresignedTokenAfterSixtySecondsWithinTokenLifetime() throws Exception {
        Instant signedAt = Instant.parse("2026-09-01T22:00:00Z");
        Instant evaluationTime = signedAt.plusSeconds(600);
        EksTokenValidator validator = validator(Clock.fixed(evaluationTime, ZoneOffset.UTC));
        String token = token(CLUSTER_NAME, signedAt, 60);

        assertTrue(validator.validate(token, CLUSTER_NAME));
    }

    @Test
    void validateAcceptsPresignedTokenAtTokenLifetimeBoundary() throws Exception {
        Instant signedAt = Instant.parse("2026-09-01T22:00:00Z");
        Instant evaluationTime = signedAt.plusSeconds(900);
        EksTokenValidator validator = validator(Clock.fixed(evaluationTime, ZoneOffset.UTC));
        String token = token(CLUSTER_NAME, signedAt, 60);

        assertTrue(validator.validate(token, CLUSTER_NAME));
    }

    @Test
    void validateRejectsExpiredToken() throws Exception {
        Instant signedAt = Instant.parse("2026-09-01T22:00:00Z");
        Instant evaluationTime = signedAt.plusSeconds(901);
        EksTokenValidator validator = validator(Clock.fixed(evaluationTime, ZoneOffset.UTC));
        String token = token(CLUSTER_NAME, signedAt, 60);

        assertFalse(validator.validate(token, CLUSTER_NAME));
    }

    @Test
    void validateAcceptsTokenWithLongerExpiryWithinAuthenticatorBound() throws Exception {
        EksTokenValidator validator = validator();
        String token = token(CLUSTER_NAME, Instant.now(), 900);

        assertTrue(validator.validate(token, CLUSTER_NAME));
    }

    @Test
    void validateAcceptsTokenWithZeroExpiryParameter() throws Exception {
        EksTokenValidator validator = validator();
        String token = token(CLUSTER_NAME, Instant.now(), 0);

        assertTrue(validator.validate(token, CLUSTER_NAME));
    }

    @Test
    void validateRejectsTokenWithExpiryExceedingAuthenticatorBound() throws Exception {
        EksTokenValidator validator = validator();
        String token = token(CLUSTER_NAME, Instant.now(), 901);

        assertFalse(validator.validate(token, CLUSTER_NAME));
    }

    @Test
    void validateRejectsTokenWithNegativeExpiry() throws Exception {
        EksTokenValidator validator = validator();
        String token = token(CLUSTER_NAME, Instant.now(), -1);

        assertFalse(validator.validate(token, CLUSTER_NAME));
    }

    @Test
    void validateRejectsTokenSignedTooFarInTheFuture() throws Exception {
        Instant now = Instant.parse("2026-09-01T22:00:00Z");
        EksTokenValidator validator = validator(Clock.fixed(now, ZoneOffset.UTC));
        String token = token(CLUSTER_NAME, now.plusSeconds(301), 60);

        assertFalse(validator.validate(token, CLUSTER_NAME));
    }

    @Test
    void validateRejectsTokenBoundToAnotherCluster() throws Exception {
        EksTokenValidator validator = validator();
        String token = token("other-cluster", Instant.now(), 60);

        assertFalse(validator.validate(token, CLUSTER_NAME));
    }

    @Test
    void validateRejectsUnknownCredentials() throws Exception {
        EksTokenValidator validator = validator();
        String token = SigV4TokenTestHelper.createEksToken(
                CLUSTER_NAME, "AKIDUNKNOWN", "unknown-secret", Instant.now(), 60);

        assertFalse(validator.validate(token, CLUSTER_NAME));
    }

    @Test
    void validateRejectsInactiveAccessKeys() throws Exception {
        IamService iamService = IamServiceTestHelper.iamServiceWithAccessKey(ACCESS_KEY_ID, SECRET_ACCESS_KEY);
        iamService.findAccessKey(ACCESS_KEY_ID).orElseThrow().setStatus("Inactive");
        EksTokenValidator validator = new EksTokenValidator(iamService);
        String token = token(CLUSTER_NAME, Instant.now(), 60);

        assertFalse(validator.validate(token, CLUSTER_NAME));
    }

    @Test
    void validateRejectsExpiredTemporaryCredentials() throws Exception {
        String accessKeyId = "ASIAEXPIREDTOKEN";
        String secretAccessKey = "expired-session-secret";
        IamService iamService = IamServiceTestHelper.iamServiceWithSessionCredential(
                accessKeyId, secretAccessKey, Instant.now().minusSeconds(1));
        EksTokenValidator validator = new EksTokenValidator(iamService);
        String token = SigV4TokenTestHelper.createEksToken(
                CLUSTER_NAME, accessKeyId, secretAccessKey, Instant.now(), 60);

        assertFalse(validator.validate(token, CLUSTER_NAME));
    }

    @Test
    void validateAcceptsTemporaryCredentialsWithTheirSessionToken() throws Exception {
        String accessKeyId = "ASIAVALIDSESSION";
        String secretAccessKey = "valid-session-secret";
        String sessionToken = "valid-session-token";
        IamService iamService = IamServiceTestHelper.iamServiceWithSessionCredential(
                accessKeyId, secretAccessKey, sessionToken, Instant.now().plusSeconds(60));
        EksTokenValidator validator = new EksTokenValidator(iamService);
        String token = SigV4TokenTestHelper.createEksToken(
                CLUSTER_NAME, accessKeyId, secretAccessKey, Instant.now(), 60, sessionToken);

        assertTrue(validator.validate(token, CLUSTER_NAME));
    }

    @Test
    void validateRejectsLegacyTemporaryCredentialsWithoutAPersistedSessionToken() throws Exception {
        String accessKeyId = "ASIALEGACYMISSING";
        String secretAccessKey = "legacy-missing-secret";
        IamService iamService = IamServiceTestHelper.iamServiceWithSessionCredential(
                accessKeyId, secretAccessKey, null, Instant.now().plusSeconds(60));
        EksTokenValidator validator = new EksTokenValidator(iamService);
        String token = SigV4TokenTestHelper.createEksToken(
                CLUSTER_NAME, accessKeyId, secretAccessKey, Instant.now(), 60, "legacy-session-token");

        assertFalse(validator.validate(token, CLUSTER_NAME));
    }

    @Test
    void validateRejectsTemporaryCredentialsWithoutTheirSessionToken() throws Exception {
        String accessKeyId = "ASIAMISSINGTOKEN";
        String secretAccessKey = "missing-session-secret";
        IamService iamService = IamServiceTestHelper.iamServiceWithSessionCredential(
                accessKeyId, secretAccessKey, "session-token", Instant.now().plusSeconds(60));
        EksTokenValidator validator = new EksTokenValidator(iamService);
        String token = SigV4TokenTestHelper.createEksToken(
                CLUSTER_NAME, accessKeyId, secretAccessKey, Instant.now(), 60);

        assertFalse(validator.validate(token, CLUSTER_NAME));
    }

    @Test
    void validateRejectsTemporaryCredentialsWithAnotherSessionToken() throws Exception {
        String accessKeyId = "ASIAMISMATCHTOKEN";
        String secretAccessKey = "mismatch-session-secret";
        IamService iamService = IamServiceTestHelper.iamServiceWithSessionCredential(
                accessKeyId, secretAccessKey, "expected-session-token", Instant.now().plusSeconds(60));
        EksTokenValidator validator = new EksTokenValidator(iamService);
        String token = SigV4TokenTestHelper.createEksToken(
                CLUSTER_NAME, accessKeyId, secretAccessKey, Instant.now(), 60, "another-session-token");

        assertFalse(validator.validate(token, CLUSTER_NAME));
    }

    @Test
    void validateRejectsMalformedToken() {
        assertFalse(validator().validate("k8s-aws-v1.not-a-presigned-sts-request", CLUSTER_NAME));
    }

    private EksTokenValidator validator() {
        return validator(Clock.systemUTC());
    }

    private EksTokenValidator validator(Clock clock) {
        IamService iamService = IamServiceTestHelper.iamServiceWithAccessKey(ACCESS_KEY_ID, SECRET_ACCESS_KEY);
        return new EksTokenValidator(iamService, clock);
    }

    private String token(String clusterName, Instant timestamp, int expirySeconds) throws Exception {
        return SigV4TokenTestHelper.createEksToken(
                clusterName, ACCESS_KEY_ID, SECRET_ACCESS_KEY, timestamp, expirySeconds);
    }

    private static String replaceDecodedToken(String token, String target, String replacement) {
        String prefix = "k8s-aws-v1.";
        String encodedRequest = token.substring(prefix.length());
        String request = new String(Base64.getUrlDecoder().decode(encodedRequest), StandardCharsets.UTF_8);
        String tamperedRequest = request.replace(target, replacement);
        return prefix + Base64Url.encode(tamperedRequest);
    }
}
