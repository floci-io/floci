package io.floci.aws.services.iam;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.EnforcementFixtures.UserCredentials;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.auth.credentials.AwsSessionCredentials;
import software.amazon.awssdk.awscore.exception.AwsServiceException;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.iam.IamClient;
import software.amazon.awssdk.services.sts.StsClient;
import software.amazon.awssdk.services.sts.model.AssumeRoleResponse;
import software.amazon.awssdk.services.sts.model.Credentials;

import java.net.URI;
import java.util.UUID;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * An AssumeRole's source identity, as the IAM user guide's page on it and AWS's own evaluation suite give it: setting
 * one needs {@code sts:SetSourceIdentity} of the caller's permissions and of the role's trust policy, the trust
 * policy reads it as {@code sts:SourceIdentity}, the response returns it, the session's requests carry it as
 * {@code aws:SourceIdentity}, and it "persists when a role is used to assume another role" and "cannot be changed
 * during the role session".
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class AssumeRoleSourceIdentityIntegrationTest {

    private static final String ACCOUNT = "444444444444";
    private static final String ASSUME_AND_SET_ACTIONS = "\"sts:AssumeRole\",\"sts:SetSourceIdentity\"";
    private static final String ASSUME_AND_SET = """
            {"Version":"2012-10-17","Statement":[{"Effect":"Allow",
              "Action":["sts:AssumeRole","sts:SetSourceIdentity"],"Resource":"*"}]}""";
    private static final String ASSUME_ONLY = """
            {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":"sts:AssumeRole","Resource":"*"}]}""";
    /** A grant of a probe call only to a request carrying {@code aws:SourceIdentity} as {@code alice}. */
    private static final String LIST_AS_ALICE = """
            {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":"iam:ListUsers","Resource":"*",
              "Condition":{"StringEquals":{"aws:SourceIdentity":"alice"}}},
              {"Effect":"Allow","Action":["sts:AssumeRole","sts:SetSourceIdentity"],"Resource":"*"}]}""";

    @TestHTTPResource("/")
    URI baseUri;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @Test
    void aSourceIdentityIsReturnedAndCarriedByTheSessionsRequests() {
        String role = role("echo", trustOfTheAccount(ASSUME_AND_SET_ACTIONS), LIST_AS_ALICE);
        try (StsClient sts = sts(user("echo", ASSUME_AND_SET))) {
            AssumeRoleResponse alice = sts.assumeRole(r -> r.roleArn(role).roleSessionName("session-a")
                    .sourceIdentity("alice"));
            assertEquals("alice", alice.sourceIdentity());
            try (IamClient asAlice = iam(alice.credentials())) {
                assertDoesNotThrow(() -> asAlice.listUsers());
            }
            AssumeRoleResponse bob = sts.assumeRole(r -> r.roleArn(role).roleSessionName("session-b")
                    .sourceIdentity("bob"));
            try (IamClient asBob = iam(bob.credentials())) {
                denied(() -> asBob.listUsers());
            }
            AssumeRoleResponse none = sts.assumeRole(r -> r.roleArn(role).roleSessionName("session-n"));
            assertNull(none.sourceIdentity());
            try (IamClient withNone = iam(none.credentials())) {
                denied(() -> withNone.listUsers());
            }
        }
    }

    /**
     * "To specify a source identity, principals (IAM users and roles) must have permissions to
     * sts:SetSourceIdentity", configured "in the role trust policy and in the principal's permissions policy": either
     * missing refuses the assume naming that action, and an assume setting none needs neither.
     */
    @Test
    void settingASourceIdentityNeedsTheCallersAndTheTrustPolicysPermission() {
        String trusting = role("trusting", trustOfTheAccount(ASSUME_AND_SET_ACTIONS),
                ASSUME_ONLY);
        try (StsClient withoutPermission = sts(user("plain", ASSUME_ONLY))) {
            AwsServiceException refused = denied(() -> withoutPermission.assumeRole(r -> r.roleArn(trusting)
                    .roleSessionName("session-s").sourceIdentity("alice")));
            assertTrue(refused.awsErrorDetails().errorMessage()
                    .contains("is not authorized to perform: sts:SetSourceIdentity"), refused.getMessage());
            assertDoesNotThrow(() -> withoutPermission.assumeRole(r -> r.roleArn(trusting)
                    .roleSessionName("session-s")));
        }
        String assumeOnly = role("assume-only", trustOfTheAccount("\"sts:AssumeRole\""), ASSUME_ONLY);
        try (StsClient permitted = sts(user("permitted", ASSUME_AND_SET))) {
            AwsServiceException refused = denied(() -> permitted.assumeRole(r -> r.roleArn(assumeOnly)
                    .roleSessionName("session-s").sourceIdentity("alice")));
            assertTrue(refused.awsErrorDetails().errorMessage()
                    .endsWith("is not authorized to perform: sts:SetSourceIdentity on resource: " + assumeOnly),
                    refused.getMessage());
            assertDoesNotThrow(() -> permitted.assumeRole(r -> r.roleArn(assumeOnly).roleSessionName("session-s")));
        }
    }

    /**
     * A chained assume carries the calling session's source identity on without passing it, the target's trust
     * policy reading it as {@code sts:SourceIdentity}. Passing another is refused with AWS's ValidationError, passing
     * the same one is not, and a session whose value the trust policy's condition does not match is refused naming
     * {@code sts:SetSourceIdentity}, as AWS's evaluation suite records. The permission is "required in both the
     * permissions policy of the principal who is assuming the role and in the role trust policy of the target role".
     */
    @Test
    void aChainedSessionCarriesItsSourceIdentityOnAndCannotChangeIt() {
        String first = role("first", trustOfTheAccount(ASSUME_AND_SET_ACTIONS),
                ASSUME_AND_SET);
        String firstWithoutPermission = role("first-plain",
                trustOfTheAccount(ASSUME_AND_SET_ACTIONS), ASSUME_ONLY);
        String second = role("second", """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow",
                  "Principal":{"AWS":"%s"},"Action":["sts:AssumeRole","sts:SetSourceIdentity"],
                  "Condition":{"StringEquals":{"sts:SourceIdentity":"alice"}}}]}""".formatted(first), LIST_AS_ALICE);
        // A trust policy naming the account, so the caller's own permissions decide what it may do, and one naming the
        // calling role itself, which grants it both actions and still leaves the caller's own permissions to decide.
        String accountTrusting = role("chain-account", trustOfTheAccount(ASSUME_AND_SET_ACTIONS), ASSUME_ONLY);
        String namesTheCaller = role("chain-names", """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow",
                  "Principal":{"AWS":"%s"},"Action":["sts:AssumeRole","sts:SetSourceIdentity"]}]}"""
                .formatted(firstWithoutPermission), ASSUME_ONLY);
        String assumeOnly = role("chain-assume-only", """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow",
                  "Principal":{"AWS":"%s"},"Action":"sts:AssumeRole"}]}""".formatted(first), ASSUME_ONLY);
        try (StsClient sts = sts(user("chain", ASSUME_AND_SET))) {
            Credentials asAlice = sts.assumeRole(r -> r.roleArn(first).roleSessionName("session-a")
                    .sourceIdentity("alice"))
                    .credentials();
            try (StsClient alice = sessionSts(asAlice)) {
                AssumeRoleResponse chained = alice.assumeRole(r -> r.roleArn(second).roleSessionName("session-c"));
                assertEquals("alice", chained.sourceIdentity());
                try (IamClient asChained = iam(chained.credentials())) {
                    assertDoesNotThrow(() -> asChained.listUsers());
                }
                assertEquals("alice", alice.assumeRole(r -> r.roleArn(second).roleSessionName("same")
                        .sourceIdentity("alice")).sourceIdentity());
                AwsServiceException changed = assertThrows(AwsServiceException.class, () -> alice.assumeRole(r -> r
                        .roleArn(second).roleSessionName("other").sourceIdentity("bob")));
                assertEquals(400, changed.statusCode());
                assertEquals("ValidationError", changed.awsErrorDetails().errorCode());
                assertEquals("The source identity is already set for this assume role session",
                        changed.awsErrorDetails().errorMessage());
                denied(() -> alice.assumeRole(r -> r.roleArn(assumeOnly).roleSessionName("session-t")));
            }
            Credentials asBob = sts.assumeRole(r -> r.roleArn(first).roleSessionName("session-b").sourceIdentity("bob"))
                    .credentials();
            try (StsClient bob = sessionSts(asBob)) {
                AwsServiceException refused = denied(() -> bob.assumeRole(r -> r.roleArn(second)
                        .roleSessionName("session-c")));
                assertTrue(refused.awsErrorDetails().errorMessage()
                        .endsWith("is not authorized to perform: sts:SetSourceIdentity on resource: " + second),
                        refused.getMessage());
            }
            Credentials withoutPermission = sts.assumeRole(r -> r.roleArn(firstWithoutPermission)
                    .roleSessionName("session-p").sourceIdentity("alice")).credentials();
            try (StsClient plain = sessionSts(withoutPermission)) {
                for (String target : new String[] {accountTrusting, namesTheCaller}) {
                    AwsServiceException refused = denied(() -> plain.assumeRole(r -> r.roleArn(target)
                            .roleSessionName("session-c")));
                    assertTrue(refused.awsErrorDetails().errorMessage()
                            .contains("is not authorized to perform: sts:SetSourceIdentity"), refused.getMessage());
                }
            }
        }
    }

    /** A source identity outside botocore's pattern is refused with AWS's ValidationError, as is one naming a colon. */
    @Test
    void aSourceIdentityOutsideItsPatternIsRefused() {
        String role = role("pattern", trustOfTheAccount(ASSUME_AND_SET_ACTIONS), ASSUME_ONLY);
        for (String value : new String[] {"bad identity", "aws:reserved"}) {
            given().contentType("application/x-www-form-urlencoded")
                    .formParam("Action", "AssumeRole").formParam("Version", "2011-06-15")
                    .formParam("RoleArn", role).formParam("RoleSessionName", "session-s")
                    .formParam("SourceIdentity", value)
                    .header("Authorization", auth(ACCOUNT, "sts"))
                    .when().post("/").then().statusCode(400)
                    .body("ErrorResponse.Error.Code", equalTo("ValidationError"))
                    .body("ErrorResponse.Error.Message", equalTo("1 validation error detected: Value '" + value
                            + "' at 'sourceIdentity' failed to satisfy constraint: Member must satisfy regular "
                            + "expression pattern: [\\w+=,.@-]*"));
        }
    }

    private String role(String name, String trust, String policy) {
        return EnforcementFixtures.createRole(cleanup, baseUri.getPort(), ACCOUNT, "/",
                "source-" + name + "-" + suffix(), trust, policy);
    }

    private static String trustOfTheAccount(String actions) {
        return """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow",
                  "Principal":{"AWS":"arn:aws:iam::%s:root"},"Action":[%s]}]}""".formatted(ACCOUNT, actions);
    }

    private UserCredentials user(String name, String policy) {
        String userName = "source-" + name + "-" + suffix();
        UserCredentials keys = EnforcementFixtures.createUser(cleanup, baseUri.getPort(), auth(ACCOUNT, "iam"),
                userName);
        EnforcementFixtures.putUserPolicy(baseUri.getPort(), auth(ACCOUNT, "iam"), userName, "p", policy);
        return keys;
    }

    private StsClient sts(UserCredentials keys) {
        return AwsTestClients.create(StsClient.builder(), keys.accessKeyId(), keys.secretAccessKey(),
                Region.US_EAST_1, baseUri);
    }

    private StsClient sessionSts(Credentials session) {
        return AwsTestClients.create(StsClient.builder(), sessionCredentials(session), Region.US_EAST_1, baseUri);
    }

    private IamClient iam(Credentials session) {
        return AwsTestClients.create(IamClient.builder(), sessionCredentials(session), Region.US_EAST_1, baseUri);
    }

    private static AwsSessionCredentials sessionCredentials(Credentials session) {
        return AwsSessionCredentials.create(session.accessKeyId(), session.secretAccessKey(), session.sessionToken());
    }

    private static AwsServiceException denied(Runnable call) {
        AwsServiceException error = assertThrows(AwsServiceException.class, call::run);
        assertEquals(403, error.statusCode());
        assertEquals("AccessDenied", error.awsErrorDetails().errorCode());
        return error;
    }

    private static String suffix() {
        return UUID.randomUUID().toString().substring(0, 8);
    }
}
