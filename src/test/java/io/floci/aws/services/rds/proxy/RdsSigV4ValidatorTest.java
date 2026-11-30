package io.floci.aws.services.rds.proxy;

import io.floci.aws.services.iam.IamService;
import io.floci.aws.testutil.IamServiceTestHelper;
import io.floci.aws.testutil.LogCapture;
import io.floci.aws.testutil.SigV4TokenTestHelper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.Instant;
import java.util.List;
import java.util.logging.LogRecord;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RdsSigV4ValidatorTest {

    private static final String S3_ONLY_POLICY = "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\","
            + "\"Action\":[\"s3:GetObject\"],\"Resource\":[\"*\"]}]}";

    private static RdsProxyBinding exampleBinding() {
        return new RdsProxyBinding("db.example.local", 3307, "us-east-1", "123456789012", "db-ABCDEFGHIJKL01234", true);
    }

    /**
     * What a PostgreSQL proxy publishes when {@code services.rds.iam-token-endpoint-binding} is
     * turned off: the token's signature and DBUser are checked, the endpoint it was generated for
     * is not.
     */
    private static RdsProxyBinding unboundBinding() {
        return new RdsProxyBinding("db.example.local", 5432, "us-east-1", "123456789012", "db-ABCDEFGHIJKL01234", false);
    }

    /**
     * Every proxy publishes a binding; a token that shows up without one has nothing to be
     * checked against and is refused rather than waved through on its signature alone.
     */
    @Test
    void validateRefusesTokenWithoutBinding() throws Exception {
        IamService iamService = IamServiceTestHelper.iamServiceWithAccessKey("AKIDRDS", "secret-rds");
        RdsSigV4Validator validator = new RdsSigV4Validator(iamService);
        String token = SigV4TokenTestHelper.createRdsToken(
                "db.example.local", 3307, "admin", "AKIDRDS", "secret-rds",
                Instant.now().minusSeconds(60), 900);

        assertFalse(validator.validate(token, "admin", null));
    }

    @Test
    void validateRejectsCallerWithoutRdsDbConnectWhenEnforcementIsOn() throws Exception {
        IamService iamService = IamServiceTestHelper.iamServiceWithUserPolicy(
                "AKIDRDS", "secret-rds", "jane", S3_ONLY_POLICY);
        RdsSigV4Validator validator = new RdsSigV4Validator(iamService, () -> true);
        String token = SigV4TokenTestHelper.createRdsToken(
                "db.example.local", 3307, "jane_doe", "AKIDRDS", "secret-rds",
                Instant.now().minusSeconds(60), 900);

        assertFalse(validator.validate(token, "jane_doe", exampleBinding()),
                "a valid token from a principal that is not allowed rds-db:connect must be rejected");
    }

    /**
     * The key IAM authorizes must be the key the signature was verified with. A token that spells
     * its signer's credential with a percent-encoded name and adds a second credential, of a key
     * IAM does not know, must not be authorized on that second key.
     */
    @Test
    void validateAuthorizesTheKeyTheSignatureWasVerifiedWith() throws Exception {
        IamService iamService = IamServiceTestHelper.iamServiceWithUserPolicy(
                "AKIDRDS", "secret-rds", "jane", S3_ONLY_POLICY);
        RdsSigV4Validator validator = new RdsSigV4Validator(iamService, () -> true);
        String token = SigV4TokenTestHelper.createRdsTokenWithASecondCredential(
                "db.example.local", 3307, "jane_doe", "AKIDRDS", "secret-rds", "AKIDUNKNOWN",
                Instant.now().minusSeconds(60), 900);

        assertFalse(validator.validate(token, "jane_doe", exampleBinding()),
                "the signer is not allowed rds-db:connect, whatever other credential the token names");
    }

    @Test
    void validateAcceptsCallerAllowedRdsDbConnectOnTheBoundDbUser() throws Exception {
        // The example policy from the AWS "IAM database authentication" guide.
        IamService iamService = IamServiceTestHelper.iamServiceWithUserPolicy(
                "AKIDRDS", "secret-rds", "jane", connectPolicyFor(
                        "arn:aws:rds-db:us-east-1:123456789012:dbuser:db-ABCDEFGHIJKL01234/jane_doe"));
        RdsSigV4Validator validator = new RdsSigV4Validator(iamService, () -> true);
        String token = SigV4TokenTestHelper.createRdsToken(
                "db.example.local", 3307, "jane_doe", "AKIDRDS", "secret-rds",
                Instant.now().minusSeconds(60), 900);

        assertTrue(validator.validate(token, "jane_doe", exampleBinding()));
    }

    /** A China database's rds-db:connect resource is an arn:aws-cn: ARN, as a China IAM policy names it. */
    @Test
    void validateAcceptsAChinaConnectGrantForADatabaseInChina() throws Exception {
        IamService iamService = IamServiceTestHelper.iamServiceWithUserPolicy(
                "AKIDRDS", "secret-rds", "jane", connectPolicyFor(
                        "arn:aws-cn:rds-db:cn-north-1:123456789012:dbuser:db-ABCDEFGHIJKL01234/jane_doe"));
        RdsSigV4Validator validator = new RdsSigV4Validator(iamService, () -> true);
        String token = SigV4TokenTestHelper.createRdsTokenWithScope(
                "db.example.local", 3307, "jane_doe", "AKIDRDS", "secret-rds", "cn-north-1", "rds-db",
                Instant.now().minusSeconds(60), 900);
        RdsProxyBinding chinaBinding = new RdsProxyBinding(
                "db.example.local", 3307, "cn-north-1", "123456789012", "db-ABCDEFGHIJKL01234", true);

        assertTrue(validator.validate(token, "jane_doe", chinaBinding));
    }

    @Test
    void validateRejectsCallerWhoseConnectGrantIsForAnotherDbUser() throws Exception {
        IamService iamService = IamServiceTestHelper.iamServiceWithUserPolicy(
                "AKIDRDS", "secret-rds", "jane", connectPolicyFor(
                        "arn:aws:rds-db:us-east-1:123456789012:dbuser:db-ABCDEFGHIJKL01234/someone_else"));
        RdsSigV4Validator validator = new RdsSigV4Validator(iamService, () -> true);
        String token = SigV4TokenTestHelper.createRdsToken(
                "db.example.local", 3307, "jane_doe", "AKIDRDS", "secret-rds",
                Instant.now().minusSeconds(60), 900);

        assertFalse(validator.validate(token, "jane_doe", exampleBinding()),
                "rds-db:connect is granted per database user, not per database");
    }

    @Test
    void validateSkipsTheConnectCheckWhenEnforcementIsOff() throws Exception {
        IamService iamService = IamServiceTestHelper.iamServiceWithUserPolicy(
                "AKIDRDS", "secret-rds", "jane", S3_ONLY_POLICY);
        RdsSigV4Validator validator = new RdsSigV4Validator(iamService);
        String token = SigV4TokenTestHelper.createRdsToken(
                "db.example.local", 3307, "jane_doe", "AKIDRDS", "secret-rds",
                Instant.now().minusSeconds(60), 900);

        assertTrue(validator.validate(token, "jane_doe", exampleBinding()),
                "without IAM enforcement a well-formed token is enough, as before");
    }

    private static String connectPolicyFor(String resourceArn) {
        return "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\","
                + "\"Action\":[\"rds-db:connect\"],\"Resource\":[\"" + resourceArn + "\"]}]}";
    }

    @Test
    void validateAcceptsTokenSignedByStandardSigV4() throws Exception {
        String accessKeyId = "AKIAORACLETEST";
        String secretAccessKey = "oracle-secret-key-value";
        IamService iamService = IamServiceTestHelper.iamServiceWithAccessKey(accessKeyId, secretAccessKey);

        RdsSigV4Validator validator = new RdsSigV4Validator(iamService);

        String token = SigV4TokenTestHelper.createRdsToken(
                "db.oracle-test.local",
                5432,
                "testuser",
                accessKeyId,
                secretAccessKey,
                Instant.now().minusSeconds(60),
                900
        );

        assertTrue(validator.validate(token, "testuser", unboundBinding()),
                "Validator must accept a well-formed SigV4 RDS authentication token");
    }

    @Test
    void validateAcceptsTokenSignedWithHostAndPort() throws Exception {
        IamService iamService = IamServiceTestHelper.iamServiceWithAccessKey("AKIDRDS", "secret-rds");

        RdsSigV4Validator validator = new RdsSigV4Validator(iamService);
        String token = SigV4TokenTestHelper.createRdsToken(
                "db.example.local",
                5432,
                "admin",
                "AKIDRDS",
                "secret-rds",
                Instant.now().minusSeconds(60),
                900
        );

        assertTrue(validator.validate(token, "admin", unboundBinding()));
    }

    @Test
    void validateRejectsTokenWhenSignedForHostWithoutPort() throws Exception {
        IamService iamService = IamServiceTestHelper.iamServiceWithAccessKey("AKIDRDS", "secret-rds");

        RdsSigV4Validator validator = new RdsSigV4Validator(iamService);
        String validToken = SigV4TokenTestHelper.createRdsToken(
                "db.example.local",
                5432,
                "admin",
                "AKIDRDS",
                "secret-rds",
                Instant.now().minusSeconds(60),
                900
        );
        String brokenToken = validToken.replace("db.example.local:5432/?", "db.example.local/?");

        assertFalse(validator.validate(brokenToken, "admin", unboundBinding()));
    }

    @Test
    void validateRejectsExpiredToken() throws Exception {
        IamService iamService = IamServiceTestHelper.iamServiceWithAccessKey("AKIDRDS", "secret-rds");

        RdsSigV4Validator validator = new RdsSigV4Validator(iamService);
        String token = SigV4TokenTestHelper.createRdsToken(
                "db.example.local",
                5432,
                "admin",
                "AKIDRDS",
                "secret-rds",
                Instant.now().minusSeconds(1200),
                900
        );

        assertFalse(validator.validate(token, "admin", unboundBinding()));
    }

    @Test
    void validateRejectsTamperedSignature() throws Exception {
        IamService iamService = IamServiceTestHelper.iamServiceWithAccessKey("AKIDRDS", "secret-rds");

        RdsSigV4Validator validator = new RdsSigV4Validator(iamService);
        String validToken = SigV4TokenTestHelper.createRdsToken(
                "db.example.local",
                5432,
                "admin",
                "AKIDRDS",
                "secret-rds",
                Instant.now().minusSeconds(60),
                900
        );
        String tamperedToken = validToken.replace("DBUser=admin", "DBUser=attacker");

        assertFalse(validator.validate(tamperedToken, "admin", unboundBinding()));
    }

    @Test
    void validateRejectsTokenWithUnknownAccessKey() throws Exception {
        IamService iamService = IamServiceTestHelper.iamServiceWithAccessKey("AKIDRDS", "secret-rds");

        RdsSigV4Validator validator = new RdsSigV4Validator(iamService);
        String token = SigV4TokenTestHelper.createRdsToken(
                "db.example.local",
                5432,
                "admin",
                "AKIDUNKNOWN",
                "wrong-secret",
                Instant.now().minusSeconds(60),
                900
        );

        assertFalse(validator.validate(token, "admin", unboundBinding()));
    }

    /**
     * A bare 12-digit access key ID that isn't registered in IAM must be rejected like any
     * other unknown key, not resolved to the well-known "test" secret. That fallback would let
     * a client forge an IAM-auth token for any account number, signed with the public "test"
     * secret, and authenticate as any matching database user — a bypass of RDS IAM
     * authentication, which is only consulted when a caller has explicitly opted into it.
     */
    @Test
    void validateRejectsUnregisteredNumericAccessKeyId() throws Exception {
        IamService iamService = IamServiceTestHelper.iamServiceWithAccessKey("AKIDRDS", "secret-rds");

        RdsSigV4Validator validator = new RdsSigV4Validator(iamService);
        String token = SigV4TokenTestHelper.createRdsToken(
                "db.example.local",
                5432,
                "admin",
                "123456789012",
                "test",
                Instant.now().minusSeconds(60),
                900
        );

        assertFalse(validator.validate(token, "admin", unboundBinding()));
    }

    @Test
    void validateRejectsTokenMissingDbUser() throws Exception {
        IamService iamService = IamServiceTestHelper.iamServiceWithAccessKey("AKIDRDS", "secret-rds");

        RdsSigV4Validator validator = new RdsSigV4Validator(iamService);
        String validToken = SigV4TokenTestHelper.createRdsToken(
                "db.example.local",
                5432,
                "admin",
                "AKIDRDS",
                "secret-rds",
                Instant.now().minusSeconds(60),
                900
        );
        String withoutDbUser = validToken.replaceFirst("DBUser=admin&", "");

        assertFalse(validator.validate(withoutDbUser, "admin", unboundBinding()));
    }

    @Test
    void validateRejectsTokenForWrongUser() throws Exception {
        IamService iamService = IamServiceTestHelper.iamServiceWithAccessKey("AKIDRDS", "secret-rds");

        RdsSigV4Validator validator = new RdsSigV4Validator(iamService);
        String token = SigV4TokenTestHelper.createRdsToken(
                "db.example.local",
                5432,
                "admin",
                "AKIDRDS",
                "secret-rds",
                Instant.now().minusSeconds(60),
                900
        );

        assertFalse(validator.validate(token, "attacker", unboundBinding()),
                "Token signed for 'admin' must be rejected when client connects as 'attacker'");
    }

    @Test
    void validateBindsTokenToPublishedMysqlEndpointAndRegion() throws Exception {
        IamService iamService = IamServiceTestHelper.iamServiceWithAccessKey("AKIDRDS", "secret-rds");
        RdsSigV4Validator validator = new RdsSigV4Validator(iamService);
        String token = SigV4TokenTestHelper.createRdsToken(
                "db.example.local", 3307, "admin", "AKIDRDS", "secret-rds",
                Instant.now().minusSeconds(60), 900);

        assertTrue(validator.validate(token, "admin",
                new RdsProxyBinding("db.example.local", 3307, "us-east-1", "123456789012", "db-ABCDEFGHIJKL01234", true)));
        assertFalse(validator.validate(token, "admin",
                new RdsProxyBinding("db.example.local", 3306, "us-east-1", "123456789012", "db-ABCDEFGHIJKL01234", true)));
    }

    @Test
    void validateAcceptsATokenForAnotherNameTheEndpointIsReachedBy() throws Exception {
        IamService iamService = IamServiceTestHelper.iamServiceWithAccessKey("AKIDRDS", "secret-rds");
        RdsSigV4Validator validator = new RdsSigV4Validator(iamService);
        String token = SigV4TokenTestHelper.createRdsToken(
                "orders.cluster-abcdefghijkl.us-east-1.rds.amazonaws.com", 3307, "admin", "AKIDRDS", "secret-rds",
                Instant.now().minusSeconds(60), 900);

        assertTrue(validator.validate(token, "admin", new RdsProxyBinding("db.example.local", 3307, "us-east-1",
                "123456789012", "db-ABCDEFGHIJKL01234", true,
                "orders.cluster-abcdefghijkl.us-east-1.rds.amazonaws.com"::equals)));
        assertFalse(validator.validate(token, "admin", new RdsProxyBinding("db.example.local", 3307, "us-east-1",
                "123456789012", "db-ABCDEFGHIJKL01234", true, "other.example.local"::equals)));
        assertFalse(validator.validate(token, "admin", new RdsProxyBinding("db.example.local", 3306, "us-east-1",
                "123456789012", "db-ABCDEFGHIJKL01234", true,
                "orders.cluster-abcdefghijkl.us-east-1.rds.amazonaws.com"::equals)));
    }

    @Test
    void validateRejectsTokenSignedForAnotherHost() throws Exception {
        IamService iamService = IamServiceTestHelper.iamServiceWithAccessKey("AKIDRDS", "secret-rds");
        RdsSigV4Validator validator = new RdsSigV4Validator(iamService);
        String token = SigV4TokenTestHelper.createRdsToken(
                "db.example.local", 3307, "admin", "AKIDRDS", "secret-rds",
                Instant.now().minusSeconds(60), 900);

        assertFalse(validator.validate(token, "admin",
                new RdsProxyBinding("other.example.local", 3307, "us-east-1", "123456789012", "db-ABCDEFGHIJKL01234", true)));
    }

    /**
     * Natively Floci advertises {@code host.docker.internal} (the name Lambda containers reach it
     * by) while host clients connect to the loopback interface; in Docker with published ports the
     * same split applies. A loopback name therefore names this same endpoint.
     */
    @ParameterizedTest
    @ValueSource(strings = {"localhost", "127.0.0.1"})
    void validateAcceptsTokenSignedForLoopbackWhenTheEndpointAdvertisesAnotherName(String loopbackHost)
            throws Exception {
        IamService iamService = IamServiceTestHelper.iamServiceWithAccessKey("AKIDRDS", "secret-rds");
        RdsSigV4Validator validator = new RdsSigV4Validator(iamService);
        String token = SigV4TokenTestHelper.createRdsToken(
                loopbackHost, 3307, "admin", "AKIDRDS", "secret-rds",
                Instant.now().minusSeconds(60), 900);

        assertTrue(validator.validate(token, "admin",
                new RdsProxyBinding("host.docker.internal", 3307, "us-east-1", "123456789012", "db-ABCDEFGHIJKL01234", true)));
    }

    @Test
    void validateRejectsLoopbackTokenSignedForAnotherPort() throws Exception {
        IamService iamService = IamServiceTestHelper.iamServiceWithAccessKey("AKIDRDS", "secret-rds");
        RdsSigV4Validator validator = new RdsSigV4Validator(iamService);
        String token = SigV4TokenTestHelper.createRdsToken(
                "localhost", 3308, "admin", "AKIDRDS", "secret-rds",
                Instant.now().minusSeconds(60), 900);

        assertFalse(validator.validate(token, "admin",
                new RdsProxyBinding("host.docker.internal", 3307, "us-east-1", "123456789012", "db-ABCDEFGHIJKL01234", true)));
    }

    @Test
    void validateRejectsTokenSignedForAnotherRegion() throws Exception {
        IamService iamService = IamServiceTestHelper.iamServiceWithAccessKey("AKIDRDS", "secret-rds");
        RdsSigV4Validator validator = new RdsSigV4Validator(iamService);
        String token = SigV4TokenTestHelper.createRdsToken(
                "db.example.local", 3307, "admin", "AKIDRDS", "secret-rds",
                Instant.now().minusSeconds(60), 900);

        assertFalse(validator.validate(token, "admin",
                new RdsProxyBinding("db.example.local", 3307, "eu-west-1", "123456789012", "db-ABCDEFGHIJKL01234", true)));
    }

    @Test
    void validateRejectsTokenSignedForAnotherService() throws Exception {
        IamService iamService = IamServiceTestHelper.iamServiceWithAccessKey("AKIDRDS", "secret-rds");
        RdsSigV4Validator validator = new RdsSigV4Validator(iamService);
        String token = SigV4TokenTestHelper.createRdsTokenWithScope(
                "db.example.local", 3307, "admin", "AKIDRDS", "secret-rds",
                "us-east-1", "s3", Instant.now().minusSeconds(60), 900);

        assertFalse(validator.validate(token, "admin",
                new RdsProxyBinding("db.example.local", 3307, "us-east-1", "123456789012", "db-ABCDEFGHIJKL01234", true)));
    }

    /**
     * PostgreSQL endpoints publish their binding with the endpoint check off when
     * {@code services.rds.iam-token-endpoint-binding} is turned off: a well-signed token for any
     * host, port and region is accepted, as it was before the check existed.
     */
    @Test
    void validateSkipsTheEndpointCheckWhenTokensAreNotBoundToTheEndpoint() throws Exception {
        IamService iamService = IamServiceTestHelper.iamServiceWithAccessKey("AKIDRDS", "secret-rds");
        RdsSigV4Validator validator = new RdsSigV4Validator(iamService);
        String token = SigV4TokenTestHelper.createRdsTokenWithScope(
                "other.example.local", 3308, "admin", "AKIDRDS", "secret-rds",
                "eu-west-1", "rds-db", Instant.now().minusSeconds(60), 900);

        assertTrue(validator.validate(token, "admin", new RdsProxyBinding(
                "db.example.local", 3307, "us-east-1", "123456789012", "db-ABCDEFGHIJKL01234", false)));
    }

    @Test
    void validateStillRequiresRdsDbConnectWhenTokensAreNotBoundToTheEndpoint() throws Exception {
        IamService iamService = IamServiceTestHelper.iamServiceWithUserPolicy(
                "AKIDRDS", "secret-rds", "jane", S3_ONLY_POLICY);
        RdsSigV4Validator validator = new RdsSigV4Validator(iamService, () -> true);
        String token = SigV4TokenTestHelper.createRdsToken(
                "db.example.local", 3307, "jane_doe", "AKIDRDS", "secret-rds",
                Instant.now().minusSeconds(60), 900);

        assertFalse(validator.validate(token, "jane_doe", new RdsProxyBinding(
                        "db.example.local", 3307, "us-east-1", "123456789012", "db-ABCDEFGHIJKL01234", false)),
                "the endpoint check being off does not turn off the rds-db:connect check");
    }

    @Test
    void validateAcceptsTokenWhenClientUsernameIsNull() throws Exception {
        IamService iamService = IamServiceTestHelper.iamServiceWithAccessKey("AKIDRDS", "secret-rds");

        RdsSigV4Validator validator = new RdsSigV4Validator(iamService);
        String token = SigV4TokenTestHelper.createRdsToken(
                "db.example.local",
                5432,
                "admin",
                "AKIDRDS",
                "secret-rds",
                Instant.now().minusSeconds(60),
                900
        );

        assertTrue(validator.validate(token, null, unboundBinding()),
                "Null clientUsername should skip the identity check (backwards compat)");
    }

    @Test
    void validateAcceptsTokenWithUrlEncodedDbUser() throws Exception {
        IamService iamService = IamServiceTestHelper.iamServiceWithAccessKey("AKIDRDS", "secret-rds");

        RdsSigV4Validator validator = new RdsSigV4Validator(iamService);
        // Username with characters that require URL encoding exercises the
        // encoding path independently of the validator's decode logic
        String token = SigV4TokenTestHelper.createRdsToken(
                "db.example.local",
                5432,
                "db+admin@example.com",
                "AKIDRDS",
                "secret-rds",
                Instant.now().minusSeconds(60),
                900
        );

        assertTrue(validator.validate(token, "db+admin@example.com", unboundBinding()));
    }

    @Test
    void validateRejectsTokenWithWrongRegion() throws Exception {
        IamService iamService = IamServiceTestHelper.iamServiceWithAccessKey("AKIDRDS", "secret-rds");

        RdsSigV4Validator validator = new RdsSigV4Validator(iamService);
        String token = SigV4TokenTestHelper.createRdsToken(
                "db.example.local",
                5432,
                "admin",
                "AKIDRDS",
                "secret-rds",
                Instant.now().minusSeconds(60),
                900
        );
        // Tampering with the region in the credential scope invalidates the signature
        String tamperedToken = token.replace("us-east-1", "eu-west-1");

        assertFalse(validator.validate(tamperedToken, "admin", unboundBinding()));
    }

    @Test
    void validateRejectsTokenMissingSignatureParameter() throws Exception {
        IamService iamService = IamServiceTestHelper.iamServiceWithAccessKey("AKIDRDS", "secret-rds");

        RdsSigV4Validator validator = new RdsSigV4Validator(iamService);
        String validToken = SigV4TokenTestHelper.createRdsToken(
                "db.example.local",
                5432,
                "admin",
                "AKIDRDS",
                "secret-rds",
                Instant.now().minusSeconds(60),
                900
        );
        String withoutSignature = validToken.replaceFirst("&X-Amz-Signature=[0-9a-f]+", "");

        assertFalse(validator.validate(withoutSignature, "admin", unboundBinding()));
    }

    @Test
    void validateAcceptsTokenSignedWithStsSessionCredentials() throws Exception {
        String accessKeyId = "ASIAIOSFODNN7EXAMPLE";
        String secretAccessKey = "sts-generated-secret-key";
        IamService iamService = IamServiceTestHelper.iamServiceWithSessionCredential(accessKeyId, secretAccessKey);

        RdsSigV4Validator validator = new RdsSigV4Validator(iamService);
        String token = SigV4TokenTestHelper.createRdsToken(
                "db.example.local",
                5432,
                "admin",
                accessKeyId,
                secretAccessKey,
                Instant.now().minusSeconds(60),
                900,
                "session-token"
        );

        assertTrue(validator.validate(token, "admin", unboundBinding()),
                "Validator must accept RDS IAM tokens signed with STS session credentials (ASIA… keys)");
    }

    /**
     * What every Lambda that connects with IAM authentication sends: a token presigned with the
     * function's execution-role credentials, whose session token carries {@code +}, {@code /} and
     * {@code =}.
     */
    @Test
    void validateAcceptsTokenSignedWithLambdaSessionCredentials() throws Exception {
        String accessKeyId = "ASIAIOSFODNN7EXAMPLE";
        String secretAccessKey = "lambda+session/secret";
        String sessionToken = "IQoJb3JpZ2luX2VjEJr+abc/def+ghi/jkl==";
        IamService iamService = IamServiceTestHelper.iamServiceWithSessionCredential(
                accessKeyId, secretAccessKey, sessionToken, Instant.now().plusSeconds(3600));
        RdsSigV4Validator validator = new RdsSigV4Validator(iamService);

        String token = SigV4TokenTestHelper.createRdsToken(
                "db.example.local", 3307, "admin", accessKeyId, secretAccessKey,
                Instant.now().minusSeconds(60), 900, sessionToken);

        assertTrue(validator.validate(token, "admin", exampleBinding()));
        assertFalse(validator.validate(token.replace("%2B", "%20"), "admin", exampleBinding()),
                "a token whose session token reads a space where the issued one has a + is another token");
    }

    @Test
    void validateRejectsStsCredentialWithoutIssuedSessionToken() throws Exception {
        String accessKeyId = "ASIAIOSFODNN7EXAMPLE";
        String secretAccessKey = "sts-generated-secret-key";
        IamService iamService = IamServiceTestHelper.iamServiceWithSessionCredential(accessKeyId, secretAccessKey);
        RdsSigV4Validator validator = new RdsSigV4Validator(iamService);

        String token = SigV4TokenTestHelper.createRdsToken(
                "db.example.local", 5432, "admin", accessKeyId, secretAccessKey,
                Instant.now().minusSeconds(60), 900);

        assertFalse(validator.validate(token, "admin", unboundBinding()));
    }

    @Test
    void validateRejectsStsCredentialWithMismatchedSessionToken() throws Exception {
        String accessKeyId = "ASIAIOSFODNN7EXAMPLE";
        String secretAccessKey = "sts-generated-secret-key";
        IamService iamService = IamServiceTestHelper.iamServiceWithSessionCredential(accessKeyId, secretAccessKey);
        RdsSigV4Validator validator = new RdsSigV4Validator(iamService);

        String token = SigV4TokenTestHelper.createRdsToken(
                "db.example.local", 5432, "admin", accessKeyId, secretAccessKey,
                Instant.now().minusSeconds(60), 900, "wrong-session-token");

        assertFalse(validator.validate(token, "admin", unboundBinding()));
    }

    @Test
    void validateRejectsExpiredStsCredentialEvenWithMatchingSessionToken() throws Exception {
        String accessKeyId = "ASIAIOSFODNN7EXAMPLE";
        String secretAccessKey = "sts-generated-secret-key";
        IamService iamService = IamServiceTestHelper.iamServiceWithSessionCredential(
                accessKeyId, secretAccessKey, "session-token", Instant.now().minusSeconds(1));
        RdsSigV4Validator validator = new RdsSigV4Validator(iamService);

        String token = SigV4TokenTestHelper.createRdsToken(
                "db.example.local", 5432, "admin", accessKeyId, secretAccessKey,
                Instant.now().minusSeconds(60), 900, "session-token");

        assertFalse(validator.validate(token, "admin", unboundBinding()));
    }

    @Test
    void validateRejectsStsTokenWithWrongSecret() throws Exception {
        String accessKeyId = "ASIAIOSFODNN7EXAMPLE";
        IamService iamService = IamServiceTestHelper.iamServiceWithSessionCredential(accessKeyId, "correct-secret");

        RdsSigV4Validator validator = new RdsSigV4Validator(iamService);
        String token = SigV4TokenTestHelper.createRdsToken(
                "db.example.local",
                5432,
                "admin",
                accessKeyId,
                "wrong-secret",
                Instant.now().minusSeconds(60),
                900
        );

        assertFalse(validator.validate(token, "admin", unboundBinding()),
                "Validator must reject STS token signed with wrong secret");
    }

    @Test
    void validateRejectsTokenSelfSignedWithUnregisteredAccessKeyAsSecret() throws Exception {
        // Only "AKIDRDS" is registered; the attacker picks an arbitrary, unregistered
        // access key and signs using that same access key as the secret. If the validator
        // ever falls back to accessKeyId as the signing secret for unknown keys, this forged
        // token would be accepted for any DB user the attacker chooses.
        IamService iamService = IamServiceTestHelper.iamServiceWithAccessKey("AKIDRDS", "secret-rds");

        RdsSigV4Validator validator = new RdsSigV4Validator(iamService);
        String forgedAccessKeyId = "AKIDFORGEDBYATTACKER";
        String token = SigV4TokenTestHelper.createRdsToken(
                "db.example.local",
                5432,
                "admin",
                forgedAccessKeyId,
                forgedAccessKeyId,
                Instant.now().minusSeconds(60),
                900
        );

        assertFalse(validator.validate(token, "admin", unboundBinding()),
                "A token self-signed with secret == accessKeyId for an unregistered access key "
                        + "must never validate; unregistered keys must fail closed");
    }

    @Test
    void validateAcceptsWellKnownLocalDevCredentialEvenWhenNotRegisteredInIam() throws Exception {
        // AwsBasicCredentials.create("test", "test") is the default local-dev credential used
        // pervasively by SDK clients against this emulator (RDS compat tests generate real IAM
        // tokens with it). It must keep working even though it is never registered in
        // IamService -- the same "test"/"test" convenience already honored by
        // S3Service/PreSignedUrlFilter, carved out explicitly rather than via the removed
        // generic unregistered-key fallback.
        IamService iamService = IamServiceTestHelper.iamServiceWithAccessKey("AKIDRDS", "secret-rds");

        RdsSigV4Validator validator = new RdsSigV4Validator(iamService);
        String token = SigV4TokenTestHelper.createRdsToken(
                "db.example.local",
                5432,
                "admin",
                "test",
                "test",
                Instant.now().minusSeconds(60),
                900
        );

        assertTrue(validator.validate(token, "admin", unboundBinding()),
                "The well-known \"test\"/\"test\" local-dev credential pair must still validate");
    }

    /**
     * The database user comes straight from the client's startup message and ends up in the
     * {@code rds-db} resource the refusal names, so one carrying line breaks must not be able
     * to forge extra log lines through that warning.
     */
    @Test
    void refusedConnectWarningStripsControlCharactersFromTheDbUser() throws Exception {
        IamService iamService = IamServiceTestHelper.iamServiceWithUserPolicy(
                "AKIDRDS", "secret-rds", "jane", S3_ONLY_POLICY);
        RdsSigV4Validator validator = new RdsSigV4Validator(iamService, () -> true);
        String dbUser = "jane\r\nINJECTED";
        String token = SigV4TokenTestHelper.createRdsToken(
                "db.example.local", 3307, dbUser, "AKIDRDS", "secret-rds",
                Instant.now().minusSeconds(60), 900);

        List<LogRecord> records = LogCapture.capture(RdsSigV4Validator.class,
                () -> assertFalse(validator.validate(token, dbUser, exampleBinding())));

        List<String> refusals = records.stream()
                .map(LogCapture::formatted)
                .filter(message -> message.contains("rds-db:connect"))
                .toList();
        assertEquals(1, refusals.size(), "expected one refusal warning, got: " + records);
        assertTrue(refusals.get(0).contains("INJECTED"));
        assertFalse(refusals.get(0).contains("\r") || refusals.get(0).contains("\n"),
                "control characters must be stripped from the warning: " + refusals.get(0));
    }

    /** A bidi override or a Unicode line separator in the database user goes the same way. */
    @Test
    void refusedConnectWarningStripsFormatCharactersAndLineSeparatorsFromTheDbUser() throws Exception {
        IamService iamService = IamServiceTestHelper.iamServiceWithUserPolicy(
                "AKIDRDS", "secret-rds", "jane", S3_ONLY_POLICY);
        RdsSigV4Validator validator = new RdsSigV4Validator(iamService, () -> true);
        String dbUser = "jane\u2028\u202EINJECTED\u202C";
        String token = SigV4TokenTestHelper.createRdsToken(
                "db.example.local", 3307, dbUser, "AKIDRDS", "secret-rds",
                Instant.now().minusSeconds(60), 900);

        List<LogRecord> records = LogCapture.capture(RdsSigV4Validator.class,
                () -> assertFalse(validator.validate(token, dbUser, exampleBinding())));

        List<String> refusals = records.stream()
                .map(LogCapture::formatted)
                .filter(message -> message.contains("rds-db:connect"))
                .toList();
        assertEquals(1, refusals.size(), "expected one refusal warning, got: " + records);
        assertTrue(refusals.get(0).contains("for user janeINJECTED because"),
                "format characters and line separators must be stripped from the warning: " + refusals.get(0));
        assertFalse(refusals.get(0).matches("(?s).*[\\p{Cf}\\p{Zl}\\p{Zp}].*"),
                "no format character or line separator may remain in the warning: " + refusals.get(0));
    }

    /**
     * A token that does not parse as a URI is quoted whole in the parser's own message, line
     * breaks included, so that message is stripped before it is logged.
     */
    @Test
    void unparseableTokenLogStripsLineBreaks() {
        IamService iamService = IamServiceTestHelper.iamServiceWithUserPolicy(
                "AKIDRDS", "secret-rds", "jane", S3_ONLY_POLICY);
        RdsSigV4Validator validator = new RdsSigV4Validator(iamService, () -> true);

        List<String> messages = logged(RdsSigV4Validator.class,
                () -> assertFalse(validator.validate("db.example.local\r\nFORGED:3307/?Action=connect",
                        "jane", exampleBinding())));

        assertEquals(1, messages.size(), "expected one validation error, got: " + messages);
        assertTrue(messages.get(0).startsWith("RDS IAM token validation error: "), messages.get(0));
        assertTrue(messages.get(0).contains("db.example.localFORGED:3307/?Action=connect"), messages.get(0));
    }

    /**
     * What this thread logged to {@code source}: plain test classes run side by side, and another
     * one validating a token would otherwise land its own lines in the capture.
     */
    private static List<String> logged(Class<?> source, Runnable action) {
        long thread = Thread.currentThread().threadId();
        return LogCapture.capture(source, action).stream()
                .filter(record -> record.getLongThreadID() == thread)
                .map(LogCapture::formatted)
                .toList();
    }
}
