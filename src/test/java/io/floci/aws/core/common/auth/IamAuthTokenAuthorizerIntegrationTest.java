package io.floci.aws.core.common.auth;

import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.EnforcementFixtures.UserCredentials;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import java.net.URI;
import java.util.List;
import java.util.UUID;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * An IAM authentication token connects only as the ElastiCache and MemoryDB guides say, with IAM enforcement on: "The
 * IAM identity needs an associated policy to grant the elasticache:Connect action to the ElastiCache cache and
 * ElastiCache user", and memorydb:Connect "to the MemoryDB cluster and MemoryDB user". The check runs outside any
 * request, as a proxy signing a user in does, with each resource's tags as condition keys.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class IamAuthTokenAuthorizerIntegrationTest {

    private static final String ACCOUNT = "741681410051";
    private static final String REGION = "us-east-1";
    private static final String CACHE = "arn:aws:elasticache:us-east-1:" + ACCOUNT + ":replicationgroup:cache-01";
    private static final String CACHE_USER = "arn:aws:elasticache:us-east-1:" + ACCOUNT + ":user:iam-user-01";
    private static final String SERVERLESS = "arn:aws:elasticache:us-east-1:" + ACCOUNT + ":serverlesscache:cache-02";
    private static final String CLUSTER = "arn:aws:memorydb:us-east-1:" + ACCOUNT + ":cluster/cluster-01";
    private static final String CLUSTER_USER = "arn:aws:memorydb:us-east-1:" + ACCOUNT + ":user/iam-user-01";

    @TestHTTPResource("/")
    URI endpoint;

    @Inject
    IamAuthTokenAuthorizer authorizer;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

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
     * aws:SourceIp. The guide lists other keys for a serverless cache, and the MemoryDB guide lists none, so neither
     * connection matches a condition on it.
     */
    @Test
    void aReplicationGroupConnectionCarriesItsAddressAsSourceIp() {
        String name = "token-" + suffix();
        UserCredentials signer = user(name);
        EnforcementFixtures.putUserPolicy(endpoint.getPort(), auth(ACCOUNT, REGION, "iam"), name, "connect", """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow",
                 "Action":["elasticache:Connect","memorydb:Connect"],"Resource":"*",
                 "Condition":{"IpAddress":{"aws:SourceIp":"203.0.113.0/24"}}}]}""");
        String token = EnforcementFixtures.presignedQuery(signer.accessKeyId(), "elasticache", REGION);
        String memoryDbToken = EnforcementFixtures.presignedQuery(signer.accessKeyId(), "memorydb", REGION);

        assertTrue(authorizer.allows(token, List.of(CACHE, CACHE_USER), "203.0.113.7"));
        assertFalse(authorizer.allows(token, List.of(CACHE, CACHE_USER), "198.51.100.7"), "from outside the range");
        assertFalse(authorizer.allows(token, List.of(CACHE, CACHE_USER), null), "from no known address");
        assertFalse(authorizer.allows(token, List.of(SERVERLESS, CACHE_USER), "203.0.113.7"), "a serverless cache");
        assertFalse(authorizer.allows(memoryDbToken, List.of(CLUSTER, CLUSTER_USER), "203.0.113.7"), "a cluster");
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
        return EnforcementFixtures.createUser(cleanup, endpoint.getPort(), auth(ACCOUNT, REGION, "iam"), name);
    }

    private void grant(String name, String action, String resources) {
        EnforcementFixtures.putUserPolicy(endpoint.getPort(), auth(ACCOUNT, REGION, "iam"), name, "connect",
                "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\",\"Action\":\"" + action
                        + "\",\"Resource\":[\"" + resources + "\"]}]}");
    }

    private static String suffix() {
        return UUID.randomUUID().toString().substring(0, 8);
    }
}
