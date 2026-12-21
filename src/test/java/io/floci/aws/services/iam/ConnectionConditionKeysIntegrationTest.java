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
import software.amazon.awssdk.awscore.exception.AwsServiceException;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.iam.IamClient;

import java.net.URI;
import java.util.UUID;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * The keys the connection a request arrived on gives it, as the IAM User Guide describes them: {@code aws:SourceIp},
 * which "is included in the request context, except when the requester uses a VPC endpoint", the address the request
 * was made from, here the test's loopback client; {@code aws:SecureTransport}, which "is always included in the
 * request context", whether the request was sent over TLS, here false, as the test calls over plain HTTP; and
 * {@code aws:referer}, which the guide says the caller provides in the {@code Referer} header.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class ConnectionConditionKeysIntegrationTest {
    private static final String ACCOUNT = "111111111111";
    private static final String LOOPBACK = "[\"127.0.0.0/8\",\"::1/128\"]";
    private static final String OTHER_RANGE = "[\"203.0.113.0/24\"]";

    @TestHTTPResource("/")
    URI baseUri;
    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @Test
    void anIdentityPolicyGrantsAndDeniesByTheAddressTheRequestCameFrom() {
        String name = "source-ip-user-" + suffix();
        UserCredentials keys = EnforcementFixtures.createUser(cleanup, baseUri.getPort(), auth(ACCOUNT, "iam"), name);
        putUserPolicy(name, "base", listUsers("Allow", LOOPBACK));
        try (IamClient caller = AwsTestClients.create(IamClient.builder(), keys.accessKeyId(), keys.secretAccessKey(),
                Region.US_EAST_1)) {
            caller.listUsers();

            putUserPolicy(name, "base", listUsers("Allow", OTHER_RANGE));
            denied(caller::listUsers);

            putUserPolicy(name, "base", listUsers("Allow", LOOPBACK));
            putUserPolicy(name, "deny", listUsers("Deny", OTHER_RANGE));
            caller.listUsers();

            putUserPolicy(name, "deny", listUsers("Deny", LOOPBACK));
            denied(caller::listUsers);
        }
    }

    @Test
    void aDenyOfRequestsNotSentOverTlsRefusesAPlainHttpRequest() {
        String name = "secure-transport-user-" + suffix();
        UserCredentials keys = EnforcementFixtures.createUser(cleanup, baseUri.getPort(), auth(ACCOUNT, "iam"), name);
        putUserPolicy(name, "base", listUsers("Allow", LOOPBACK));
        putUserPolicy(name, "deny", overPlainHttp("true"));
        try (IamClient caller = AwsTestClients.create(IamClient.builder(), keys.accessKeyId(), keys.secretAccessKey(),
                Region.US_EAST_1)) {
            caller.listUsers();

            putUserPolicy(name, "deny", overPlainHttp("false"));
            denied(caller::listUsers);
        }
    }

    @Test
    void aPolicyReadsTheRefererTheRequestNames() {
        String name = "referer-user-" + suffix();
        UserCredentials keys = EnforcementFixtures.createUser(cleanup, baseUri.getPort(), auth(ACCOUNT, "iam"), name);
        putUserPolicy(name, "base", listUsers("Allow", LOOPBACK));
        try (IamClient caller = AwsTestClients.create(IamClient.builder(), keys.accessKeyId(), keys.secretAccessKey(),
                Region.US_EAST_1)) {
            putUserPolicy(name, "deny", denyListUsersWhere("aws:Referer", "https://www.example.com/*"));
            caller.listUsers();
            denied(() -> caller.listUsers(request -> request.overrideConfiguration(
                    override -> override.putHeader("Referer", "https://www.example.com/page.html"))));
        }
    }

    /**
     * The guide says the caller provides {@code aws:UserAgent} in an HTTP header, and the Athena ODBC driver's release
     * notes say a policy matches it against the driver's {@code User-Agent}, so the header the client sends decides.
     */
    @Test
    void aPolicyReadsTheUserAgentTheRequestSends() {
        String name = "user-agent-user-" + suffix();
        UserCredentials keys = EnforcementFixtures.createUser(cleanup, baseUri.getPort(), auth(ACCOUNT, "iam"), name);
        putUserPolicy(name, "base", listUsers("Allow", LOOPBACK));
        try (IamClient caller = AwsTestClients.create(IamClient.builder(), keys.accessKeyId(), keys.secretAccessKey(),
                Region.US_EAST_1)) {
            putUserPolicy(name, "deny", denyListUsersWhere("aws:UserAgent", "*lib/AmazonAthenaODBC#*"));
            caller.listUsers();
            denied(() -> caller.listUsers(request -> request.overrideConfiguration(
                    override -> override.putHeader("User-Agent", "odbc lib/AmazonAthenaODBC#2.1.0"))));
        }
    }

    private static String listUsers(String effect, String sourceIps) {
        return """
                {"Version":"2012-10-17","Statement":[{"Effect":"%s","Action":"iam:ListUsers","Resource":"*",
                "Condition":{"IpAddress":{"aws:SourceIp":%s}}}]}""".formatted(effect, sourceIps);
    }

    /** A deny of ListUsers for a request whose {@code aws:SecureTransport} is {@code secure}. */
    private static String overPlainHttp(String secure) {
        return """
                {"Version":"2012-10-17","Statement":[{"Effect":"Deny","Action":"iam:ListUsers","Resource":"*",
                "Condition":{"Bool":{"aws:SecureTransport":"%s"}}}]}""".formatted(secure);
    }

    /** A deny of ListUsers for a request whose {@code key} is like {@code pattern}. */
    private static String denyListUsersWhere(String key, String pattern) {
        return """
                {"Version":"2012-10-17","Statement":[{"Effect":"Deny","Action":"iam:ListUsers","Resource":"*",
                "Condition":{"StringLike":{"%s":"%s"}}}]}""".formatted(key, pattern);
    }

    private void putUserPolicy(String name, String policyName, String policy) {
        EnforcementFixtures.putUserPolicy(baseUri.getPort(), auth(ACCOUNT, "iam"), name, policyName, policy);
    }

    private static void denied(Runnable operation) {
        AwsServiceException error = assertThrows(AwsServiceException.class, operation::run);
        assertEquals(403, error.statusCode());
        assertEquals("AccessDenied", error.awsErrorDetails().errorCode());
    }

    private static String suffix() {
        return UUID.randomUUID().toString().substring(0, 8);
    }
}
