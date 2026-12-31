package io.floci.aws.core.common.auth;

import com.fasterxml.jackson.core.JsonProcessingException;
import io.floci.aws.core.common.IamEnforcementFilter;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.rds.proxy.RdsProxyBinding;
import io.floci.aws.services.rds.proxy.RdsSigV4Validator;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.EnforcementFixtures.UserCredentials;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.OrganizationsFixture;
import io.floci.aws.testing.PartitionCleanup;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.floci.aws.testutil.LogCapture;
import io.floci.aws.testutil.SigV4TokenTestHelper;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import java.net.URI;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.logging.LogRecord;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * An IAM authentication token connects only as the ElastiCache, MemoryDB, RDS and Aurora DSQL guides say, with IAM
 * enforcement on: "The IAM identity needs an associated policy to grant the elasticache:Connect action to the
 * ElastiCache cache and ElastiCache user", memorydb:Connect "to the MemoryDB cluster and MemoryDB user", "Specify
 * rds-db:connect to allow connections to the DB instance", and dsql:DbConnectAdmin for the admin role and
 * dsql:DbConnect for any other. The check runs outside any request, as a proxy signing a user in does, with each
 * resource's tags as condition keys.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class IamAuthTokenAuthorizerIntegrationTest {

    private static final String ACCOUNT = "741681410051";
    private static final String DEFAULT_ACCOUNT = "000000000000";
    private static final String MANAGEMENT = "626262626262";
    private static final String REGION = "us-east-1";
    private static final String CACHE = "arn:aws:elasticache:us-east-1:" + ACCOUNT + ":replicationgroup:cache-01";
    private static final String CACHE_USER = "arn:aws:elasticache:us-east-1:" + ACCOUNT + ":user:iam-user-01";
    private static final String SERVERLESS = "arn:aws:elasticache:us-east-1:" + ACCOUNT + ":serverlesscache:cache-02";
    private static final String CLUSTER = "arn:aws:memorydb:us-east-1:" + ACCOUNT + ":cluster/cluster-01";
    private static final String CLUSTER_USER = "arn:aws:memorydb:us-east-1:" + ACCOUNT + ":user/iam-user-01";
    private static final String DB_USER = "arn:aws:rds-db:us-east-1:" + ACCOUNT + ":dbuser:db-ABCDEFGHIJKL01234/jane_doe";
    private static final RdsProxyBinding DATABASE = new RdsProxyBinding("db.example.local", 3307, REGION, ACCOUNT,
            "db-ABCDEFGHIJKL01234", true);
    private static final String DSQL_CLUSTER = "arn:aws:dsql:us-east-1:" + ACCOUNT + ":cluster/abcdefghijklmnopqrstuvwxyz";

    @TestHTTPResource("/")
    URI endpoint;

    @Inject
    IamAuthTokenAuthorizer authorizer;

    @Inject
    RdsSigV4Validator rdsValidator;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    private final OrganizationsFixture organizations = new OrganizationsFixture();
    private final List<Runnable> detachments = new ArrayList<>();

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @AfterEach
    void removeTheOrganization() {
        for (Runnable detach : detachments.reversed()) {
            detach.run();
        }
        detachments.clear();
        organizations.cleanup();
    }

    @Test
    void aTokenConnectsWhenItsSignerMayConnectToTheCacheAndTheUser() {
        String name = "token-" + suffix();
        UserCredentials signer = user(name);
        String token = EnforcementFixtures.presignedQuery(signer.accessKeyId(), "elasticache", REGION);

        assertFalse(authorizer.allows(token, List.of(CACHE, CACHE_USER), null), "no policy grants elasticache:Connect");
        grant(name, "elasticache:Connect", CACHE);
        assertFalse(authorizer.allows(token, List.of(CACHE, CACHE_USER), null), "granted on the cache, not the user");
        grant(name, "elasticache:Connect", CACHE + "\",\"" + CACHE_USER);
        assertTrue(authorizer.allows(token, List.of(CACHE, CACHE_USER), null));
    }

    @Test
    void aMemoryDbTokenNeedsMemoryDbConnectOnTheClusterAndTheUser() {
        String name = "token-" + suffix();
        UserCredentials signer = user(name);
        String token = EnforcementFixtures.presignedQuery(signer.accessKeyId(), "memorydb", REGION);

        grant(name, "elasticache:Connect", "*");
        assertFalse(authorizer.allows(token, List.of(CLUSTER, CLUSTER_USER), null),
                "elasticache:Connect is not MemoryDB's");
        grant(name, "memorydb:Connect", CLUSTER + "\",\"" + CLUSTER_USER);
        assertTrue(authorizer.allows(token, List.of(CLUSTER, CLUSTER_USER), null));
    }

    /**
     * "Specify rds-db:connect to allow connections to the DB instance": the grant is on the database user's ARN, so one
     * for another user of the same database lets the token in as nobody else.
     */
    @Test
    void anRdsTokenNeedsRdsDbConnectOnTheDatabaseUserItSignsInAs() {
        String name = "token-" + suffix();
        UserCredentials signer = user(name);
        String token = EnforcementFixtures.presignedQuery(signer.accessKeyId(), "rds-db", REGION);

        grant(name, "rds-db:connect", DB_USER.replace("jane_doe", "someone_else"));
        assertTrue(authorizer.refusal(token, "jane_doe", List.of(DB_USER), null).isPresent(),
                "granted on another database user");
        grant(name, "rds-db:connect", DB_USER);
        assertTrue(authorizer.refusal(token, "jane_doe", List.of(DB_USER), null).isEmpty());
    }

    /**
     * The connection is checked as a signed request is, so a service control policy over the signer's account refuses
     * it whatever the signer's own policy grants.
     */
    @Test
    void aServiceControlPolicyRefusesAnRdsConnectionItsSignerIsGranted() throws JsonProcessingException {
        organizations.request(MANAGEMENT, "CreateOrganization", "{\"FeatureSet\":\"ALL\"}")
                .post("/").then().statusCode(200);
        String rootId = organizations.request(MANAGEMENT, "ListRoots", "{}")
                .post("/").then().statusCode(200).extract().jsonPath().getString("Roots[0].Id");
        organizations.request(MANAGEMENT, "EnablePolicyType", "{\"RootId\":\"" + rootId
                + "\",\"PolicyType\":\"SERVICE_CONTROL_POLICY\"}").post("/").then().statusCode(200);
        String unitId = organizations.createOu(MANAGEMENT, rootId, "databases");
        String member = organizations.createAccount(MANAGEMENT, "databases@example.com", "databases", unitId, rootId);
        String name = "token-" + suffix();
        UserCredentials signer = user(member, name);
        grant(member, name, "rds-db:connect", "*");
        String token = EnforcementFixtures.presignedQuery(signer.accessKeyId(), "rds-db", REGION);
        String dbUser = DB_USER.replace(ACCOUNT, member);

        assertEquals(Optional.empty(), authorizer.refusal(token, "jane_doe", List.of(dbUser), null));
        String content = "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Deny\","
                + "\"Action\":\"rds-db:connect\",\"Resource\":\"*\"}]}";
        String policyId = organizations.request(MANAGEMENT, "CreatePolicy", "{\"Name\":\"deny-connect-" + suffix()
                        + "\",\"Type\":\"SERVICE_CONTROL_POLICY\",\"Description\":\"deny rds-db:connect\","
                        + "\"Content\":" + JacksonConfig.jsonMapper().writeValueAsString(content) + "}")
                .post("/").then().statusCode(200).extract().jsonPath().getString("Policy.PolicySummary.Id");
        organizations.request(MANAGEMENT, "AttachPolicy", "{\"PolicyId\":\"" + policyId + "\",\"TargetId\":\""
                + unitId + "\"}").post("/").then().statusCode(200);
        detachments.add(() -> {
            organizations.request(MANAGEMENT, "DetachPolicy", "{\"PolicyId\":\"" + policyId + "\",\"TargetId\":\""
                    + unitId + "\"}").post("/");
            organizations.request(MANAGEMENT, "DeletePolicy", "{\"PolicyId\":\"" + policyId + "\"}").post("/");
        });

        assertTrue(authorizer.refusal(token, "jane_doe", List.of(dbUser), null).orElse("")
                .endsWith("with an explicit deny in a service control policy"));
    }

    /**
     * The database user a token signs in as is part of the resource a refused connection is logged with, by the
     * enforcement filter and by this check, and is logged without the control characters it carries, so it cannot
     * forge a log line.
     */
    @Test
    void aRefusedConnectionIsLoggedWithoutTheControlCharactersOfItsDatabaseUser() {
        UserCredentials signer = user("token-" + suffix());
        String token = EnforcementFixtures.presignedQuery(signer.accessKeyId(), "rds-db", REGION);
        String dbUser = "jane\r\nINJECTED";
        List<LogRecord> refusals = new ArrayList<>();

        List<LogRecord> records = new ArrayList<>(LogCapture.capture(IamEnforcementFilter.class, () -> refusals.addAll(
                LogCapture.capture(IamAuthTokenAuthorizer.class, () -> assertTrue(authorizer.refusal(token, dbUser,
                        List.of(DB_USER.replace("jane_doe", dbUser)), null).isPresent())))));
        records.addAll(refusals);

        List<String> logged = records.stream().map(LogCapture::formatted).filter(message -> message.contains("jane"))
                .toList();
        assertEquals(2, logged.size(), "expected the denial and the refusal, got: " + logged);
        for (String line : logged) {
            assertTrue(line.contains("janeINJECTED"), line);
            assertFalse(line.contains("\r") || line.contains("\n"), line);
        }
    }

    /**
     * The key checked is the one the token's signature was verified with: a token naming a second credential, of a key
     * granted rds-db:connect, signs its signer in only once the signer is granted it too.
     */
    @Test
    void anRdsTokenIsCheckedForTheKeyThatSignedIt() throws Exception {
        String name = "token-" + suffix();
        UserCredentials signer = user(name);
        String other = "token-" + suffix();
        UserCredentials granted = user(other);
        grant(other, "rds-db:connect", "*");
        String token = SigV4TokenTestHelper.createRdsTokenWithASecondCredential("db.example.local", 3307, "jane_doe",
                signer.accessKeyId(), signer.secretAccessKey(), granted.accessKeyId(), Instant.now().minusSeconds(60),
                900);

        assertFalse(rdsValidator.validate(token, "jane_doe", DATABASE), "the signer is not allowed rds-db:connect");
        grant(name, "rds-db:connect", DB_USER);
        assertTrue(rdsValidator.validate(token, "jane_doe", DATABASE));
    }

    /**
     * A proxy reads the signing key in the database's account, outside any request: a key of that account signs in to
     * it, and a key of another account does not, whatever it is granted.
     */
    @Test
    void anRdsTokenSignsInWithAKeyOfTheDatabasesAccount() throws Exception {
        String name = "token-" + suffix();
        UserCredentials own = user(name);
        grant(name, "rds-db:connect", DB_USER);
        String elsewhere = "token-" + suffix();
        UserCredentials other = user(DEFAULT_ACCOUNT, elsewhere);
        grant(DEFAULT_ACCOUNT, elsewhere, "rds-db:connect", "*");

        assertTrue(rdsValidator.validate(SigV4TokenTestHelper.createRdsToken("db.example.local", 3307, "jane_doe",
                own.accessKeyId(), own.secretAccessKey(), Instant.now().minusSeconds(60), 900), "jane_doe", DATABASE));
        assertFalse(rdsValidator.validate(SigV4TokenTestHelper.createRdsToken("db.example.local", 3307, "jane_doe",
                other.accessKeyId(), other.secretAccessKey(), Instant.now().minusSeconds(60), 900), "jane_doe",
                DATABASE));
    }

    /**
     * "Use dsql:DbConnectAdmin if you're using the admin role" and "Use dsql:DbConnect if you're using a custom
     * database role": a token signs in as admin only with the first, and as any other role only with the second.
     */
    @Test
    void aDsqlTokenNeedsTheActionItsGuideNamesForTheRoleItSignsInAs() {
        String name = "token-" + suffix();
        UserCredentials signer = user(name);
        String token = EnforcementFixtures.presignedQuery(signer.accessKeyId(), "dsql", REGION);

        grant(name, "dsql:DbConnect", DSQL_CLUSTER);
        assertTrue(authorizer.refusal(token, "app_role", List.of(DSQL_CLUSTER), null).isEmpty());
        assertTrue(authorizer.refusal(token, "admin", List.of(DSQL_CLUSTER), null).isPresent(),
                "admin needs dsql:DbConnectAdmin");
        grant(name, "dsql:DbConnectAdmin", DSQL_CLUSTER);
        assertTrue(authorizer.refusal(token, "admin", List.of(DSQL_CLUSTER), null).isEmpty());
        assertTrue(authorizer.refusal(token, "app_role", List.of(DSQL_CLUSTER), null).isPresent(),
                "the grant now names dsql:DbConnectAdmin alone");
    }

    /** A token is signed for its service, as SigV4 requires: one signed for another service connects to nothing. */
    @Test
    void aTokenSignedForAnotherServiceIsRefused() {
        String name = "token-" + suffix();
        UserCredentials signer = user(name);
        grant(name, "memorydb:Connect", "*");

        assertFalse(authorizer.allows(EnforcementFixtures.presignedQuery(signer.accessKeyId(), "elasticache", REGION),
                List.of(CLUSTER, CLUSTER_USER), null));
    }

    /**
     * "When using IAM authentication with replication groups, aws:SourceIp and aws:ResourceTag/%s (from associated
     * replication groups and users) are supported": a grant on users tagged {@code team=blue} lets the token connect
     * as the blue user, and not to a cache without the tag.
     */
    @Test
    void aResourcesTagsAreConditionKeys() {
        String admin = auth(ACCOUNT, REGION, "elasticache");
        String id = "blue-" + suffix();
        given().port(endpoint.getPort()).header("Authorization", admin).formParam("Action", "CreateUser")
                .formParam("UserId", id).formParam("UserName", id).formParam("Engine", "redis")
                .formParam("AccessString", "on ~* +@all").formParam("AuthenticationMode.Type", "iam")
                .formParam("Tags.Tag.1.Key", "team").formParam("Tags.Tag.1.Value", "blue")
                .when().post("/").then().statusCode(200);
        cleanup.register(() -> given().port(endpoint.getPort()).header("Authorization", admin)
                .formParam("Action", "DeleteUser").formParam("UserId", id).when().post("/"));
        String name = "token-" + suffix();
        UserCredentials signer = user(name);
        EnforcementFixtures.putUserPolicy(endpoint.getPort(), auth(ACCOUNT, REGION, "iam"), name, "connect", """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":"elasticache:Connect","Resource":"*",
                 "Condition":{"StringEquals":{"aws:ResourceTag/team":"blue"}}}]}""");
        String token = EnforcementFixtures.presignedQuery(signer.accessKeyId(), "elasticache", REGION);
        String blueUser = "arn:aws:elasticache:us-east-1:" + ACCOUNT + ":user:" + id;

        assertTrue(authorizer.allows(token, List.of(blueUser), null));
        assertFalse(authorizer.allows(token, List.of(CACHE, blueUser), null), "the cache carries no team=blue tag");
    }

    /**
     * "When using IAM authentication with replication groups, aws:SourceIp and aws:ResourceTag/%s (from associated
     * replication groups and users) are supported": a connection to a replication group carries its address as
     * aws:SourceIp, and so does one to an Aurora DSQL cluster, whose resource-based policy guide says "Use condition
     * keys like aws:SourceVpc and aws:SourceIp to control network access". The ElastiCache guide lists other keys for a
     * serverless cache, and the MemoryDB and RDS guides list none, so none of those connections matches a condition on
     * it.
     */
    @Test
    void aConnectionCarriesItsAddressAsSourceIpWhereItsGuideListsTheKey() {
        String name = "token-" + suffix();
        UserCredentials signer = user(name);
        EnforcementFixtures.putUserPolicy(endpoint.getPort(), auth(ACCOUNT, REGION, "iam"), name, "connect", """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow",
                 "Action":["elasticache:Connect","memorydb:Connect","dsql:DbConnect","rds-db:connect"],"Resource":"*",
                 "Condition":{"IpAddress":{"aws:SourceIp":"203.0.113.0/24"}}}]}""");
        String token = EnforcementFixtures.presignedQuery(signer.accessKeyId(), "elasticache", REGION);
        String memoryDbToken = EnforcementFixtures.presignedQuery(signer.accessKeyId(), "memorydb", REGION);
        String dsqlToken = EnforcementFixtures.presignedQuery(signer.accessKeyId(), "dsql", REGION);
        String rdsToken = EnforcementFixtures.presignedQuery(signer.accessKeyId(), "rds-db", REGION);

        assertTrue(authorizer.allows(token, List.of(CACHE, CACHE_USER), "203.0.113.7"));
        assertFalse(authorizer.allows(token, List.of(CACHE, CACHE_USER), "198.51.100.7"), "from outside the range");
        assertFalse(authorizer.allows(token, List.of(CACHE, CACHE_USER), null), "from no known address");
        assertFalse(authorizer.allows(token, List.of(SERVERLESS, CACHE_USER), "203.0.113.7"), "a serverless cache");
        assertFalse(authorizer.allows(memoryDbToken, List.of(CLUSTER, CLUSTER_USER), "203.0.113.7"), "a cluster");
        assertTrue(authorizer.allows(dsqlToken, List.of(DSQL_CLUSTER), "203.0.113.7"));
        assertFalse(authorizer.allows(dsqlToken, List.of(DSQL_CLUSTER), "198.51.100.7"), "a DSQL cluster from outside");
        assertFalse(authorizer.allows(rdsToken, List.of(DB_USER), "203.0.113.7"), "an RDS database user");
    }

    @Test
    void resourcesOfAnotherAccountOrNoneAreRefused() {
        String name = "token-" + suffix();
        UserCredentials signer = user(name);
        grant(name, "elasticache:Connect", "*");
        String token = EnforcementFixtures.presignedQuery(signer.accessKeyId(), "elasticache", REGION);

        assertFalse(authorizer.allows(token, List.of(), null));
        assertFalse(authorizer.allows(token, List.of(CACHE,
                "arn:aws:elasticache:us-east-1:741681410052:user:iam-user-01"), null), "two accounts in one sign-in");
        assertTrue(authorizer.allows(token, List.of(CACHE, CACHE_USER), null));
        // A user persisted before its ARN was stored is named by its default-Region ARN, wherever its cache is.
        assertTrue(authorizer.allows(token, List.of(
                "arn:aws:elasticache:eu-west-1:" + ACCOUNT + ":replicationgroup:cache-03", CACHE_USER), null));
    }

    @Test
    void aKeyIamDoesNotKnowIsRefused() {
        assertFalse(authorizer.allows(EnforcementFixtures.presignedQuery("AKIAUNKNOWNTOKEN0001", "elasticache", REGION),
                List.of(CACHE, CACHE_USER), null));
    }

    private UserCredentials user(String name) {
        return user(ACCOUNT, name);
    }

    private UserCredentials user(String account, String name) {
        return EnforcementFixtures.createUser(cleanup, endpoint.getPort(), auth(account, REGION, "iam"), name);
    }

    private void grant(String name, String action, String resources) {
        grant(ACCOUNT, name, action, resources);
    }

    private void grant(String account, String name, String action, String resources) {
        EnforcementFixtures.putUserPolicy(endpoint.getPort(), auth(account, REGION, "iam"), name, "connect",
                "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\",\"Action\":\"" + action
                        + "\",\"Resource\":[\"" + resources + "\"]}]}");
    }

    private static String suffix() {
        return UUID.randomUUID().toString().substring(0, 8);
    }
}
