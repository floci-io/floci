package io.floci.aws.services.iam;

import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.InMemoryStorage;
import io.floci.aws.services.iam.model.CallerContext;
import io.floci.aws.services.iam.model.SessionCreds;
import io.floci.aws.services.lambda.launcher.LambdaExecutionRoleCredentials;
import io.floci.aws.services.lambda.model.LambdaFunction;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Optional;

import static io.floci.aws.testing.IamTestPolicies.EMPTY_POLICY_DOCUMENT;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class LambdaExecutionRoleCredentialsTest {

    private static final String ACCOUNT_ID = "000000000000";
    private static final String ROLE_NAME = "LambdaExecutionRole";
    private static final String ROLE_ARN = "arn:aws:iam::" + ACCOUNT_ID + ":role/" + ROLE_NAME;
    private static final String POLICY = """
            {"Version":"2012-10-17","Statement":[
              {"Effect":"Deny","Action":"s3:*","Resource":"*"}
            ]}
            """;

    private IamService iamService;
    private LambdaExecutionRoleCredentials credentials;

    @BeforeEach
    void setUp() {
        iamService = new IamService(
                new InMemoryStorage<>(),
                new InMemoryStorage<>(),
                new InMemoryStorage<>(),
                new InMemoryStorage<>(),
                new InMemoryStorage<>(),
                new InMemoryStorage<>(),
                new InMemoryStorage<>(),
                new RegionResolver("us-east-1", ACCOUNT_ID));
        iamService.createRole(ROLE_NAME, "/", EMPTY_POLICY_DOCUMENT, null, 0, null);
        iamService.putRolePolicy(ROLE_NAME, "DenyS3", POLICY);
        credentials = new LambdaExecutionRoleCredentials(iamService);
    }

    @Test
    void knownRoleMintsRegisteredNonExpiringSessionCredentials() {
        LambdaFunction function = function(ROLE_ARN);

        SessionCreds session = credentials.forFunction(function).orElseThrow();

        assertTrue(session.accessKeyId().startsWith("ASIA"));
        assertEquals(20, session.accessKeyId().length());
        assertEquals(40, session.secretAccessKey().length());
        assertEquals(200, session.sessionToken().length());
        CallerContext caller = iamService.resolveCallerContext(session.accessKeyId());
        assertNotNull(caller);
        assertEquals(List.of(POLICY), caller.identityPolicies());
        assertEquals(
                "arn:aws:sts::000000000000:assumed-role/LambdaExecutionRole/function",
                iamService.resolveCallerArn(session.accessKeyId()).orElseThrow());
    }

    @Test
    void anAccountSessionResolvesToItsAccountUntilItIsRevoked() {
        SessionCreds first = credentials.forAccount("111122223333");
        SessionCreds second = credentials.forAccount("111122223333");

        assertTrue(first.accessKeyId().startsWith("ASIA"));
        assertNotEquals(first.accessKeyId(), second.accessKeyId());
        assertEquals(Optional.of("111122223333"), iamService.resolveAccountId(first.accessKeyId()));

        credentials.unregister("111122223333", first.accessKeyId());

        assertEquals(Optional.empty(), iamService.resolveAccountId(first.accessKeyId()));
        assertEquals(Optional.of("111122223333"), iamService.resolveAccountId(second.accessKeyId()));
    }

    @Test
    void anAccountSessionActsAsTheAccountRoot() {
        SessionCreds session = credentials.forAccount("111122223333");

        assertEquals(Optional.of("arn:aws:iam::111122223333:root"),
                iamService.resolveCallerArn(session.accessKeyId()));
    }

    @Test
    void anAccountSessionLeftByAStoppedProcessIsSweptAtStartup() {
        SessionCreds orphaned = credentials.forAccount("111122223333");

        assertEquals(1, iamService.sweepOrphanedLambdaExecutionRoleSessions());

        assertEquals(Optional.empty(), iamService.resolveAccountId(orphaned.accessKeyId()));
    }

    @Test
    void publishedVersionWithoutAccountIdResolvesAccountFromFunctionArn() {
        // publishVersion builds the snapshot field by field and never copies accountId, so a
        // version-qualified invoke must resolve the account from the function ARN. Keying off the
        // field alone drops to the placeholder credentials and skips IAM enforcement entirely,
        // while $LATEST still enforces.
        LambdaFunction version = function(ROLE_ARN);
        version.setAccountId(null);
        version.setVersion("1");
        version.setFunctionArn(
                "arn:aws:lambda:us-east-1:" + ACCOUNT_ID + ":function:function:1");

        assertEquals(ACCOUNT_ID, LambdaExecutionRoleCredentials.sessionAccountId(version));

        SessionCreds session = credentials.forFunction(version).orElseThrow();

        assertEquals(List.of(POLICY),
                iamService.resolveCallerContext(session.accessKeyId()).identityPolicies());
    }

    @Test
    void withoutAnAccountAnywhereKeepsCredentialFallback() {
        LambdaFunction function = function(ROLE_ARN);
        function.setAccountId(null);
        function.setFunctionArn(null);

        assertEquals(Optional.empty(), credentials.forFunction(function));
    }

    @Test
    void unknownRoleKeepsCredentialFallback() {
        assertTrue(credentials.forFunction(
                function("arn:aws:iam::000000000000:role/UnknownRole")).isEmpty());
    }

    @Test
    void missingOrMalformedRoleKeepsCredentialFallback() {
        for (String role : new String[]{null, "", "   ", "not-an-arn", "arn:aws:s3:::bucket"}) {
            assertEquals(Optional.empty(), credentials.forFunction(function(role)), role);
        }
    }

    @Test
    void differentFunctionsSharingSameRoleMintDistinctAssumedRoleIds() {
        LambdaFunction func1 = function(ROLE_ARN);
        func1.setFunctionName("func-1");
        LambdaFunction func2 = function(ROLE_ARN);
        func2.setFunctionName("func-2");

        SessionCreds session1 = credentials.forFunction(func1).orElseThrow();
        SessionCreds session2 = credentials.forFunction(func2).orElseThrow();

        String userId1 = iamService.resolveCallerUserId(session1.accessKeyId(), session1.sessionToken()).orElseThrow();
        String userId2 = iamService.resolveCallerUserId(session2.accessKeyId(), session2.sessionToken()).orElseThrow();

        assertNotEquals(userId1, userId2);
        assertTrue(userId1.endsWith(":func-1"), "First function user ID should end with function name");
        assertTrue(userId2.endsWith(":func-2"), "Second function user ID should end with function name");
    }

    private static LambdaFunction function(String roleArn) {
        LambdaFunction function = new LambdaFunction();
        function.setFunctionName("function");
        function.setAccountId(ACCOUNT_ID);
        function.setRole(roleArn);
        return function;
    }
}
