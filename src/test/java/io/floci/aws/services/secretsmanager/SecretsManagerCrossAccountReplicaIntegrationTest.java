package io.floci.aws.services.secretsmanager;

import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.floci.aws.testing.TestAccounts;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import java.net.URI;
import java.util.UUID;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.allOf;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasItems;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.nullValue;
import static org.hamcrest.Matchers.startsWith;

/** A secret replicated to another account, each account's requests checked by IAM as on AWS. */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class SecretsManagerCrossAccountReplicaIntegrationTest {

    @TestHTTPResource("/")
    static URI baseUri;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    private final String owner = TestAccounts.randomId();
    private final String other = TestAccounts.randomId();
    private final String name = "cross-replica-" + UUID.randomUUID().toString().substring(0, 8);
    private String primaryArn;
    private String replicaArn;
    private String replicaKey;

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @BeforeEach
    void createBothSecrets() {
        String primaryKey = key(owner);
        replicaKey = key(other);
        primaryArn = secret(owner, "{\"Name\":\"%s\",\"SecretString\":\"one\",\"KmsKeyId\":\"%s\"}"
                .formatted(name, primaryKey));
        cleanup.register(() -> call(owner, "DeleteSecret", forced(primaryArn)));
        replicaArn = secret(other, "{\"Name\":\"%s\",\"CrossAccountPrimaryARN\":\"%s\",\"KmsKeyId\":\"%s\"}"
                .formatted(name, primaryArn, replicaKey));
        cleanup.register(() -> {
            call(owner, "DisassociateCrossAccountReplica", link());
            call(other, "StopReplicationToReplica", named(replicaArn));
            call(other, "DeleteSecret", forced(replicaArn));
        });
    }

    @Test
    void aReplicaFollowsItsPrimaryUntilEitherAccountStops() {
        call(other, "GetSecretValue", named(replicaArn)).statusCode(400)
                .body("__type", equalTo("ResourceNotFoundException"));
        call(other, "DescribeSecret", named(replicaArn)).statusCode(200)
                .body("CrossAccountPrimary.PrimarySecretARN", equalTo(primaryArn))
                .body("CrossAccountPrimary.ReplicationStatus", equalTo("Pending"));
        call(other, "ListResourcePolicies", named(replicaArn)).statusCode(200)
                .body("ResourcePolicies.PolicyName", hasItems("cross-account-replication"));
        call(other, "GetResourcePolicy", "{\"SecretId\":\"%s\",\"PolicyName\":\"cross-account-replication\"}"
                .formatted(replicaArn)).statusCode(200)
                .body("ResourcePolicy", containsString("arn:aws:iam::" + owner + ":root"));
        call(other, "PutSecretValue", "{\"SecretId\":\"%s\",\"SecretString\":\"x\"}".formatted(replicaArn))
                .statusCode(400).body("__type", equalTo("InvalidRequestException"));

        allowPrimaryAccount();
        // The two accounts are in no organization, which the default restriction asks for.
        call(owner, "AssociateCrossAccountReplica", link()).statusCode(400)
                .body("__type", equalTo("AccessDeniedException"))
                .body("message", allOf(startsWith("User: arn:aws:iam::" + owner + ":root is not authorized to perform: "
                        + "secretsmanager:AcceptCrossAccountReplication on resource: " + replicaArn),
                        containsString("with an explicit deny in a resource-based policy")));
        call(owner, "AssociateCrossAccountReplica", unrestricted()).statusCode(200)
                .body("ARN", equalTo(primaryArn)).body("CrossAccountReplicaARN", equalTo(replicaArn))
                .body("ReplicationStatus", equalTo("InProgress"));
        call(owner, "DescribeSecret", named(primaryArn)).statusCode(200)
                .body("CrossAccountReplicas", hasSize(1))
                .body("CrossAccountReplicas[0].ReplicaSecretARN", equalTo(replicaArn))
                .body("CrossAccountReplicas[0].ReplicationStatus", equalTo("InSync"))
                .body("CrossAccountReplicas[0].ReplicationRoleARN", nullValue());

        call(owner, "PutSecretValue", "{\"SecretId\":\"%s\",\"SecretString\":\"two\"}".formatted(primaryArn))
                .statusCode(200);
        call(other, "GetSecretValue", named(replicaArn)).statusCode(200).body("SecretString", equalTo("two"));

        call(owner, "DeleteSecret", forced(primaryArn)).statusCode(400)
                .body("__type", equalTo("InvalidRequestException"));
        call(owner, "DisassociateCrossAccountReplica", link()).statusCode(200)
                .body("CrossAccountReplicaARN", equalTo(replicaArn));
        call(owner, "DescribeSecret", named(primaryArn)).statusCode(200).body("CrossAccountReplicas", nullValue());
        call(other, "DescribeSecret", named(replicaArn)).statusCode(200)
                .body("CrossAccountPrimary.ReplicationStatus", equalTo("Detached"));
        call(other, "StopReplicationToReplica", named(replicaArn)).statusCode(200).body("ARN", equalTo(replicaArn));
        call(other, "ListResourcePolicies", named(replicaArn)).statusCode(200).body("ResourcePolicies", hasSize(0));
    }

    @Test
    void theCallerOfEachChangeNeedsTheReplicasKeyAndTheAccept() {
        // The key's policy lets nobody of the primary's account use it yet.
        call(owner, "AssociateCrossAccountReplica", unrestricted()).statusCode(400)
                .body("__type", equalTo("AccessDeniedException")).body("message", containsString("kms:Encrypt"));
        allowPrimaryAccount();

        String user = user("""
                {"Effect":"Allow","Action":["secretsmanager:AssociateCrossAccountReplica",\
                "secretsmanager:GetSecretValue","secretsmanager:PutSecretValue","kms:*"],"Resource":"*"}""");
        call(user, "AssociateCrossAccountReplica", unrestricted()).statusCode(400)
                .body("message", containsString("secretsmanager:AcceptCrossAccountReplication"));
        call(owner, "AssociateCrossAccountReplica", unrestricted()).statusCode(200);

        // Writing the primary succeeds, and the copy fails as this caller may not encrypt under the replica's key.
        String writer = user("""
                {"Effect":"Allow","Action":["secretsmanager:PutSecretValue","kms:Decrypt","kms:GenerateDataKey"],\
                "Resource":"*"}""");
        call(writer, "PutSecretValue", "{\"SecretId\":\"%s\",\"SecretString\":\"two\"}".formatted(primaryArn))
                .statusCode(200);
        call(owner, "DescribeSecret", named(primaryArn)).statusCode(200)
                .body("CrossAccountReplicas[0].ReplicationStatus", equalTo("Failed"))
                .body("CrossAccountReplicas[0].StatusMessage", allOf(startsWith("Replication failed: "),
                        containsString("kms:Encrypt")));
        call(owner, "AssociateCrossAccountReplica", unrestricted()).statusCode(200);
        call(other, "GetSecretValue", named(replicaArn)).statusCode(200).body("SecretString", equalTo("two"));
    }

    @Test
    void stoppingFromTheReplicaNeedsTheDeletionOfTheManagedPolicyByItsName() {
        String action = "{\"Effect\":\"Allow\",\"Action\":\"secretsmanager:StopReplicationToReplica\","
                + "\"Resource\":\"*\"}";
        String delete = ",{\"Effect\":\"Allow\",\"Action\":\"secretsmanager:DeleteResourcePolicy\",\"Resource\":\"*\","
                + "\"Condition\":{\"StringEquals\":{\"secretsmanager:PolicyName\":\"%s\"}}}";
        for (String refused : new String[] {action, action + delete.formatted("default")}) {
            call(userOf(other, refused), "StopReplicationToReplica", named(replicaArn)).statusCode(400)
                    .body("message", containsString("secretsmanager:DeleteResourcePolicy"));
        }
        call(userOf(other, action + delete.formatted("cross-account-replication")), "StopReplicationToReplica",
                named(replicaArn)).statusCode(200);
    }

    /** The statement the user guide adds to the replica's key policy, beside the account's own. */
    private void allowPrimaryAccount() {
        String policy = """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Principal":{"AWS":"arn:aws:iam::%s:root"},\
                "Action":"kms:*","Resource":"*"},{"Effect":"Allow","Principal":"*","Action":"kms:Encrypt",\
                "Resource":"*","Condition":{"StringEquals":{"kms:CallerAccount":"%s",\
                "kms:EncryptionContext:SecretARN":"%s"}}}]}""".formatted(other, owner, replicaArn);
        kms(other, "PutKeyPolicy",
                "{\"KeyId\":\"%s\",\"PolicyName\":\"default\",\"Policy\":\"%s\"}"
                        .formatted(replicaKey, policy.replace("\"", "\\\""))).statusCode(200);
    }

    private String user(String statements) {
        return userOf(owner, statements);
    }

    private String userOf(String account, String statements) {
        String user = "cross-" + UUID.randomUUID().toString().substring(0, 8);
        String iam = auth(account, "iam");
        String key = EnforcementFixtures.createUser(cleanup, baseUri.getPort(), iam, user).accessKeyId();
        EnforcementFixtures.putUserPolicy(baseUri.getPort(), iam, user, "p",
                "{\"Version\":\"2012-10-17\",\"Statement\":[" + statements + "]}");
        return key;
    }

    private String key(String account) {
        String arn = kms(account, "CreateKey", "{}").statusCode(200).extract().path("KeyMetadata.Arn");
        cleanup.register(() -> kms(account, "ScheduleKeyDeletion", "{\"KeyId\":\"%s\"}".formatted(arn)));
        return arn;
    }

    private String secret(String account, String request) {
        return call(account, "CreateSecret", request).statusCode(200).extract().path("ARN");
    }

    private String link() {
        return "{\"SecretId\":\"%s\",\"CrossAccountReplicaARN\":\"%s\"}".formatted(primaryArn, replicaArn);
    }

    private String unrestricted() {
        return link().replace("}", ",\"ReplicaRestriction\":\"NoRestriction\"}");
    }

    private static String named(String arn) {
        return "{\"SecretId\":\"%s\"}".formatted(arn);
    }

    private static String forced(String arn) {
        return "{\"SecretId\":\"%s\",\"ForceDeleteWithoutRecovery\":true}".formatted(arn);
    }

    private static ValidatableResponse call(String accessKeyId, String operation, String body) {
        return json(accessKeyId, "secretsmanager", "secretsmanager." + operation, body);
    }

    private static ValidatableResponse kms(String accessKeyId, String operation, String body) {
        return json(accessKeyId, "kms", "TrentService." + operation, body);
    }

    private static ValidatableResponse json(String accessKeyId, String service, String target, String body) {
        return given().header("Authorization", auth(accessKeyId, service)).header("X-Amz-Target", target)
                .contentType("application/x-amz-json-1.1").body(body).post("/").then();
    }
}
