package io.floci.aws.services.organizations;

import io.floci.aws.core.common.RequestContext;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.EnforcementFixtures.Session;
import io.floci.aws.testing.EnforcementFixtures.UserCredentials;
import io.floci.aws.testing.OrganizationsFixture;
import io.floci.aws.testing.PartitionCleanup;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.arc.Arc;
import io.quarkus.arc.ManagedContext;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.AwsCredentials;
import software.amazon.awssdk.auth.credentials.AwsSessionCredentials;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.ec2.model.Filter;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.sqs.SqsClient;
import software.amazon.awssdk.services.ssm.SsmClient;
import software.amazon.awssdk.services.ssm.model.ParameterType;
import software.amazon.awssdk.services.sts.StsClient;
import software.amazon.awssdk.services.sts.model.Credentials;
import software.amazon.awssdk.services.sts.model.StsException;
import tools.jackson.core.type.TypeReference;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.containsInAnyOrder;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The end of a closed account's post-closure period, end to end: the account leaves its organization, its
 * credentials stay refused, what it stored is deleted and never seeded again, and the other accounts keep theirs.
 *
 * <p>Runs as its own management account. The tests end the period by handing the sweep a later time, and judge the
 * closed account's resources by the stored records, since no credential of it can list them any more. Each test ends
 * with {@code /_floci/state/reset}, which also forgets the permanently closed account.
 */
@QuarkusTest
class OrganizationsPostClosureIntegrationTest {

    private static final String MANAGEMENT_ACCOUNT = "868686868686";
    private static final String SECRET = "test";
    private static final Duration POST_CLOSURE_PERIOD = Duration.ofDays(90);
    private static final List<List<String>> STORES = List.of(
            List.of("s3", "s3-buckets.json"),
            List.of("sqs", "sqs-queues.json"),
            List.of("ssm", "ssm-parameters.json"),
            List.of("ec2", "ec2-vpcs.json"),
            List.of("iam", "iam-users.json"),
            List.of("iam", "iam-access-keys.json"));

    @TestHTTPResource("/")
    URI endpoint;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @Inject
    OrganizationsPostClosureScheduler scheduler;

    @Inject
    StorageFactory storageFactory;

    @Inject
    Ec2Service ec2Service;

    @Inject
    RequestContext requestContext;

    private final OrganizationsFixture organizations = new OrganizationsFixture();
    private String closed;
    private String open;

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @BeforeEach
    void createOrganizationWithTwoMembers() {
        organizations.request(MANAGEMENT_ACCOUNT, "CreateOrganization", "{\"FeatureSet\":\"ALL\"}")
                .post("/").then().statusCode(200);
        closed = organizations.createAccount(MANAGEMENT_ACCOUNT, "closed@example.com", "Closed");
        open = organizations.createAccount(MANAGEMENT_ACCOUNT, "open@example.com", "Open");
    }

    /** Runs before the cleanup extension, which then finds no user left to delete. */
    @AfterEach
    void resetState() {
        given().post("/_floci/state/reset").then().statusCode(200);
    }

    @Test
    void theAccountLeavesItsOrganizationAndItsCredentialsStayRefused() {
        Session session = EnforcementFixtures.assumeRole(endpoint.getPort(), MANAGEMENT_ACCOUNT,
                "arn:aws:iam::" + closed + ":role/OrganizationAccountAccessRole");
        AwsCredentials sessionKey = AwsSessionCredentials.create(session.accessKeyId(), SECRET, session.sessionToken());
        assertEquals(closed, callerAccount(sessionKey));
        closeAccount(closed);

        scheduler.tick(Instant.now().plus(POST_CLOSURE_PERIOD));

        organizations.request(MANAGEMENT_ACCOUNT, "DescribeAccount", "{\"AccountId\":\"" + closed + "\"}")
                .post("/").then().statusCode(400)
                .body("__type", equalTo("AccountNotFoundException"));
        organizations.request(MANAGEMENT_ACCOUNT, "ListAccounts", "{}")
                .post("/").then().statusCode(200)
                .body("Accounts.Id", containsInAnyOrder(MANAGEMENT_ACCOUNT, open));
        for (AwsCredentials key : List.of(AwsBasicCredentials.create(closed, SECRET), sessionKey)) {
            assertRefused(key);
        }
        assertEquals(open, callerAccount(AwsBasicCredentials.create(open, SECRET)));
        assertEquals(MANAGEMENT_ACCOUNT, callerAccount(AwsBasicCredentials.create(MANAGEMENT_ACCOUNT, SECRET)));
    }

    @Test
    void theAccountStaysAsItIsUntilThePeriodEnds() {
        createResources(closed);
        closeAccount(closed);

        scheduler.tick(Instant.now().plus(POST_CLOSURE_PERIOD).minus(Duration.ofHours(1)));

        organizations.request(MANAGEMENT_ACCOUNT, "DescribeAccount", "{\"AccountId\":\"" + closed + "\"}")
                .post("/").then().statusCode(200)
                .body("Account.State", equalTo("CLOSED"));
        for (List<String> store : STORES) {
            assertTrue(accountsStoringIn(store).contains(closed), store + " keeps the closed account's records");
        }
    }

    @Test
    void theAccountsResourcesAreDeletedAndTheOtherAccountsKeepTheirs() {
        createResources(closed);
        UserCredentials openUser = createResources(open);
        closeAccount(closed);

        scheduler.tick(Instant.now().plus(POST_CLOSURE_PERIOD));

        for (List<String> store : STORES) {
            Set<String> accounts = accountsStoringIn(store);
            assertFalse(accounts.contains(closed), store + " still holds the closed account's records");
            assertTrue(accounts.contains(open), store + " lost the open account's records");
        }
        assertEquals(open, callerAccount(
                AwsBasicCredentials.create(openUser.accessKeyId(), openUser.secretAccessKey())));
        try (AccountClients clients = clientsOf(open)) {
            assertEquals(List.of("post-closure-" + open), clients.s3().listBuckets().buckets().stream()
                    .map(bucket -> bucket.name()).toList());
            assertEquals(1, clients.sqs().listQueues().queueUrls().size());
            assertEquals("kept", clients.ssm().getParameter(request -> request.name("/post-closure/value"))
                    .parameter().value());
            assertEquals(1, clients.ec2().describeVpcs(request -> request.filters(
                    Filter.builder().name("is-default").values("true").build())).vpcs().size());
        }
    }

    /** The keys are deleted with the account's IAM data, and none becomes a key of the default account. */
    @Test
    void theAccessKeysOfTheAccountsIamUserStayRefused() {
        UserCredentials user = EnforcementFixtures.createUser(cleanup, endpoint.getPort(), auth(closed, "iam"),
                "post-closure");
        AwsCredentials userKey = AwsBasicCredentials.create(user.accessKeyId(), user.secretAccessKey());
        AwsCredentials userSessionKey = sessionKeyOf(userKey);
        assertEquals(closed, callerAccount(userKey));
        assertEquals(closed, callerAccount(userSessionKey));
        // Unsigned, so it is the default account's, as an unknown key's POST would be.
        String bucket = "post-closure-" + UUID.randomUUID();
        given().put("/" + bucket).then().statusCode(200);
        closeAccount(closed);

        scheduler.tick(Instant.now().plus(POST_CLOSURE_PERIOD));

        assertFalse(accountsStoringIn(List.of("iam", "iam-access-keys.json")).contains(closed));
        assertRefused(userKey);
        assertRefused(userSessionKey);
        given().multiPart("key", "object")
                .multiPart("x-amz-credential", user.accessKeyId() + "/20261222/us-east-1/s3/aws4_request")
                .multiPart("file", "object", "body".getBytes(StandardCharsets.UTF_8), "text/plain")
                .post("/" + bucket).then().statusCode(403)
                .body("Error.Code", equalTo("InvalidAccessKeyId"));
    }

    @Test
    void aResetForgetsThePermanentlyClosedAccount() {
        AwsCredentials key = AwsBasicCredentials.create(closed, SECRET);
        closeAccount(closed);
        scheduler.tick(Instant.now().plus(POST_CLOSURE_PERIOD));
        assertThrows(StsException.class, () -> callerAccount(key));

        given().post("/_floci/state/reset").then().statusCode(200);

        assertEquals(closed, callerAccount(key));
    }

    /** Nothing of the account has asked for its default network before, as after a restart of Floci. */
    @Test
    void theClosedAccountGetsNoDefaultNetworkAgain() {
        closeAccount(closed);
        scheduler.tick(Instant.now().plus(POST_CLOSURE_PERIOD));

        ensureDefaultResourcesAs(closed);
        ensureDefaultResourcesAs(open);

        Set<String> accounts = accountsStoringIn(List.of("ec2", "ec2-vpcs.json"));
        assertFalse(accounts.contains(closed), "the closed account was given a default VPC");
        assertTrue(accounts.contains(open));
    }

    @Test
    void theOrganizationCanBeDeletedOnceTheClosedAccountHasLeft() {
        closeAccount(closed);
        organizations.request(MANAGEMENT_ACCOUNT, "RemoveAccountFromOrganization", "{\"AccountId\":\"" + open + "\"}")
                .post("/").then().statusCode(200);
        organizations.request(MANAGEMENT_ACCOUNT, "DeleteOrganization", "{}")
                .post("/").then().statusCode(400)
                .body("__type", equalTo("OrganizationNotEmptyException"));

        scheduler.tick(Instant.now().plus(POST_CLOSURE_PERIOD));

        organizations.request(MANAGEMENT_ACCOUNT, "ListAccounts", "{}")
                .post("/").then().statusCode(200)
                .body("Accounts.Id", contains(MANAGEMENT_ACCOUNT));
        organizations.request(MANAGEMENT_ACCOUNT, "DeleteOrganization", "{}")
                .post("/").then().statusCode(200);
        assertThrows(StsException.class, () -> callerAccount(AwsBasicCredentials.create(closed, SECRET)));
    }

    /** A bucket, a queue, a parameter, a default VPC and an IAM user in the account; the user's access key. */
    private UserCredentials createResources(String account) {
        try (AccountClients clients = clientsOf(account)) {
            clients.s3().createBucket(request -> request.bucket("post-closure-" + account));
            clients.sqs().createQueue(request -> request.queueName("post-closure"));
            clients.ssm().putParameter(request -> request.name("/post-closure/value").value("kept")
                    .type(ParameterType.STRING));
            // The first EC2 call of an account in a Region gives it its default VPC.
            clients.ec2().describeVpcs();
        }
        return EnforcementFixtures.createUser(cleanup, endpoint.getPort(), auth(account, "iam"), "post-closure");
    }

    /** Signed with the account's 12-digit key. */
    private AccountClients clientsOf(String account) {
        AwsCredentials key = AwsBasicCredentials.create(account, SECRET);
        return new AccountClients(
                AwsTestClients.create(S3Client.builder().forcePathStyle(true), key, Region.US_EAST_1, endpoint),
                AwsTestClients.create(SqsClient.builder(), key, Region.US_EAST_1, endpoint),
                AwsTestClients.create(SsmClient.builder(), key, Region.US_EAST_1, endpoint),
                AwsTestClients.create(Ec2Client.builder(), key, Region.US_EAST_1, endpoint));
    }

    /** The accounts that hold a record in the store, whatever the record is. */
    private Set<String> accountsStoringIn(List<String> store) {
        AccountAwareStorageBackend<Object> records = storageFactory.create(store.get(0), store.get(1),
                new TypeReference<Map<String, Object>>() {});
        return records.scopes();
    }

    private void ensureDefaultResourcesAs(String account) {
        ManagedContext context = Arc.container().requestContext();
        context.activate();
        try {
            requestContext.setAccountId(account);
            ec2Service.ensureDefaultResources("us-east-1");
        } finally {
            context.terminate();
        }
    }

    private void closeAccount(String accountId) {
        organizations.request(MANAGEMENT_ACCOUNT, "CloseAccount", "{\"AccountId\":\"" + accountId + "\"}")
                .post("/").then().statusCode(200);
    }

    private void assertRefused(AwsCredentials credentials) {
        StsException refused = assertThrows(StsException.class, () -> callerAccount(credentials));
        assertEquals(403, refused.statusCode());
        assertEquals("InvalidClientTokenId", refused.awsErrorDetails().errorCode());
    }

    private AwsCredentials sessionKeyOf(AwsCredentials userKey) {
        try (StsClient sts = AwsTestClients.create(StsClient.builder(), userKey, Region.US_EAST_1, endpoint)) {
            Credentials session = sts.getSessionToken().credentials();
            return AwsSessionCredentials.create(session.accessKeyId(), session.secretAccessKey(),
                    session.sessionToken());
        }
    }

    private String callerAccount(AwsCredentials credentials) {
        try (StsClient sts = AwsTestClients.create(StsClient.builder(), credentials, Region.US_EAST_1, endpoint)) {
            return sts.getCallerIdentity().account();
        }
    }

    private record AccountClients(S3Client s3, SqsClient sqs, SsmClient ssm, Ec2Client ec2) implements AutoCloseable {
        @Override
        public void close() {
            s3.close();
            sqs.close();
            ssm.close();
            ec2.close();
        }
    }
}
