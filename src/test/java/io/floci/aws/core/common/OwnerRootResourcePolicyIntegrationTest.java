package io.floci.aws.core.common;

import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.OrganizationsFixture;
import io.floci.aws.testing.PartitionCleanup;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.response.Response;
import io.restassured.specification.RequestSpecification;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.Map;
import java.util.UUID;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;

/**
 * Under IAM enforcement alone, an account's root key on a resource of its own account that has a policy: the policy
 * restricts the root as it restricts any other principal ("you can specify the root user as the principal in a
 * resource-based policy or an ACL", IAM User Guide), whether or not an organization's SCPs reach the account, except
 * where the resource's service says its policies do not ("Resource-based policies don't restrict access for the root
 * user", Aurora DSQL).
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class OwnerRootResourcePolicyIntegrationTest {

    /** An account no organization holds, so no SCP reaches it. */
    private static final String ACCOUNT = "471747174717";
    private static final String ROOT = "arn:aws:iam::" + ACCOUNT + ":root";
    private static final String DSQL_ACCOUNT = "472747274727";
    /** Its own management account, so no other class under this profile meets this organization. */
    private static final String MANAGEMENT = "473747374737";
    private static final String REGION = "us-east-1";

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    private final OrganizationsFixture organizations = new OrganizationsFixture();

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @AfterEach
    void removeTheOrganization() {
        organizations.cleanup();
    }

    /**
     * A bucket policy denying its owner's root refuses the root what it denies, with no SCP reaching the account,
     * except the three bucket policy operations botocore says the owner's root calls past it.
     */
    @Test
    void aBucketPolicyRefusesItsOwnersRootWhatItDenies() {
        String bucket = "owner-root-" + UUID.randomUUID().toString().substring(0, 8);
        s3().put("/" + bucket).then().statusCode(200);
        cleanup.register(() -> s3().delete("/" + bucket));
        s3().body("hello").put("/" + bucket + "/object.txt").then().statusCode(200);
        cleanup.register(() -> s3().delete("/" + bucket + "/object.txt"));
        String copies = bucket + "-copies";
        s3().put("/" + copies).then().statusCode(200);
        cleanup.register(() -> s3().delete("/" + copies));
        cleanup.register(() -> s3().delete("/" + copies + "/copy.txt"));
        s3().contentType("application/json").body("""
                {"Version":"2012-10-17","Statement":[
                  {"Effect":"Deny","Principal":{"AWS":"%s"},
                   "Action":["s3:GetBucketTagging","s3:GetBucketPolicy","s3:GetObject"],
                   "Resource":["arn:aws:s3:::%s","arn:aws:s3:::%s/*"]}
                ]}""".formatted(ROOT, bucket, bucket))
                .put("/" + bucket + "?policy").then().statusCode(200);

        s3().get("/" + bucket + "?tagging").then().statusCode(403).body("Error.Code", equalTo("AccessDenied"));
        s3().get("/" + bucket + "/object.txt").then().statusCode(403).body("Error.Code", equalTo("AccessDenied"));
        // A copy reads its source as s3:GetObject, which the source's policy denies the root too.
        s3().header("x-amz-copy-source", "/" + bucket + "/object.txt").put("/" + copies + "/copy.txt")
                .then().statusCode(403).body("Error.Code", equalTo("AccessDenied"));
        s3().get("/" + bucket + "?policy").then().statusCode(200);
        s3().get("/" + bucket + "?versioning").then().statusCode(200);

        s3().delete("/" + bucket + "?policy").then().statusCode(204);
        s3().get("/" + bucket + "?tagging").then().statusCode(404).body("Error.Code", equalTo("NoSuchTagSet"));
        s3().get("/" + bucket + "/object.txt").then().statusCode(200).body(equalTo("hello"));
        s3().header("x-amz-copy-source", "/" + bucket + "/object.txt").put("/" + copies + "/copy.txt")
                .then().statusCode(200);
    }

    /**
     * ReEncrypt is checked as the actions its parts take, kms:ReEncryptFrom on the key it decrypts with and
     * kms:ReEncryptTo on the one it encrypts with, so a key policy denying the root kms:ReEncryptFrom refuses it.
     */
    @Test
    void aKeyPolicyRefusesItsOwnersRootThePartOfAReEncryptItDenies() {
        String source = kms("CreateKey", "{}").then().statusCode(200).extract().path("KeyMetadata.Arn");
        String destination = kms("CreateKey", "{}").then().statusCode(200).extract().path("KeyMetadata.Arn");
        String plaintext = Base64.getEncoder().encodeToString("owner-root".getBytes(StandardCharsets.UTF_8));
        String ciphertext = kms("Encrypt", "{\"KeyId\":\"" + source + "\",\"Plaintext\":\"" + plaintext + "\"}")
                .then().statusCode(200).extract().path("CiphertextBlob");
        String reEncrypt = "{\"CiphertextBlob\":\"" + ciphertext + "\",\"DestinationKeyId\":\"" + destination + "\"}";
        kms("ReEncrypt", reEncrypt).then().statusCode(200);

        String denying = "{\"Version\":\"2012-10-17\",\"Statement\":["
                + "{\"Effect\":\"Allow\",\"Principal\":{\"AWS\":\"" + ROOT + "\"},\"Action\":\"kms:*\","
                + "\"Resource\":\"*\"},"
                + "{\"Effect\":\"Deny\",\"Principal\":{\"AWS\":\"" + ROOT + "\"},\"Action\":\"kms:ReEncryptFrom\","
                + "\"Resource\":\"*\"}]}";
        kms("PutKeyPolicy", "{\"KeyId\":\"" + source + "\",\"PolicyName\":\"default\",\"Policy\":"
                + quoted(denying) + "}").then().statusCode(200);

        kms("ReEncrypt", reEncrypt).then().statusCode(400).body("__type", equalTo("AccessDeniedException"));
        kms("Decrypt", "{\"CiphertextBlob\":\"" + ciphertext + "\"}").then().statusCode(200);
    }

    /**
     * A cluster policy denying its owner's root leaves the root its cluster, with no SCP reaching the account as with
     * one, which has the root decided in full.
     */
    @Test
    void aDsqlClusterPolicyLeavesItsOwnersRootItsCluster() {
        rootGetsItsClusterPastAPolicyDenyingIt(DSQL_ACCOUNT);

        organizations.request(MANAGEMENT, "CreateOrganization", "{\"FeatureSet\":\"ALL\"}")
                .post("/").then().statusCode(200);
        String rootId = organizations.request(MANAGEMENT, "ListRoots", "{}")
                .post("/").then().statusCode(200).extract().jsonPath().getString("Roots[0].Id");
        // FullAWSAccess is already attached to a new root, so enabling SCPs denies nothing on its own.
        organizations.request(MANAGEMENT, "EnablePolicyType", "{\"RootId\":\"" + rootId
                + "\",\"PolicyType\":\"SERVICE_CONTROL_POLICY\"}").post("/").then().statusCode(200);
        String unitId = organizations.createOu(MANAGEMENT, rootId, "workloads");
        String member = organizations.createAccount(MANAGEMENT, "dsql-root@example.com", "dsql-root", unitId,
                rootId);
        rootGetsItsClusterPastAPolicyDenyingIt(member);
    }

    private void rootGetsItsClusterPastAPolicyDenyingIt(String account) {
        String identifier = dsql(account).body(Map.of("deletionProtectionEnabled", false)).post("/cluster")
                .then().statusCode(200).extract().path("identifier");
        cleanup.register(() -> dsql(account).delete("/cluster/" + identifier));
        dsql(account).body(Map.of("policy", "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Deny\","
                        + "\"Principal\":{\"AWS\":\"arn:aws:iam::" + account + ":root\"},"
                        + "\"Action\":\"dsql:GetCluster\",\"Resource\":\"*\"}]}"))
                .post("/cluster/" + identifier + "/policy").then().statusCode(200);

        dsql(account).get("/cluster/" + identifier).then().statusCode(200)
                .body("identifier", equalTo(identifier));
    }

    private static RequestSpecification s3() {
        return given().header("Authorization", EnforcementFixtures.auth(ACCOUNT, "s3"));
    }

    private static Response kms(String action, String body) {
        return given().header("Authorization", EnforcementFixtures.auth(ACCOUNT, "kms"))
                .header("X-Amz-Target", "TrentService." + action)
                .contentType("application/x-amz-json-1.1")
                .body(body)
                .post("/");
    }

    private static String quoted(String json) {
        return "\"" + json.replace("\\", "\\\\").replace("\"", "\\\"") + "\"";
    }

    private static RequestSpecification dsql(String account) {
        return given().header("Authorization", EnforcementFixtures.auth(account, REGION, "dsql"))
                .contentType("application/json");
    }
}
