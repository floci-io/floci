package io.floci.aws.services.s3;

import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.OrganizationsFixture;
import io.floci.aws.testing.PartitionCleanup;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;

/**
 * Under IAM enforcement alone, the root of a bucket owner's account that an organization's SCPs reach, which
 * IamEnforcementFilter decides in full rather than letting through: botocore's S3 model says "the root principal in a
 * bucket owner's Amazon Web Services account can perform the GetBucketPolicy, PutBucketPolicy, and DeleteBucketPolicy
 * API actions, even if their bucket policy explicitly denies the root principal's access", which only VPC endpoint
 * policies and Organizations policies can block.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class S3BucketPolicyOwnerRootScpIntegrationTest {

    /** Its own management account, so no other class under this profile meets this organization. */
    private static final String MANAGEMENT = "393939393939";

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    private final OrganizationsFixture organizations = new OrganizationsFixture();
    private final List<Runnable> detachments = new ArrayList<>();

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @AfterEach
    void removeWhatWasAttached() {
        for (Runnable detach : detachments.reversed()) {
            detach.run();
        }
        detachments.clear();
        organizations.cleanup();
    }

    /**
     * A bucket policy denying everyone the three operations leaves the owner's root able to call them, while it still
     * refuses the root any other action it names, and an SCP denying one of them refuses it.
     */
    @Test
    void theOwnersRootCallsTheBucketPolicyPastItsDenyButNotPastAnScp() {
        String unitId = memberUnit();
        String account = organizations.createAccount(MANAGEMENT, "s3-root@example.com", "s3-root", unitId,
                rootId());
        String bucket = "policy-owner-root-" + UUID.randomUUID().toString().substring(0, 8);
        given()
                .header("Authorization", EnforcementFixtures.auth(account, "s3"))
        .when()
                .put("/" + bucket)
        .then()
                .statusCode(200);
        cleanup.register(() -> given().header("Authorization", EnforcementFixtures.auth(account, "s3"))
                .delete("/" + bucket));
        String denyAll = """
                {"Version":"2012-10-17","Statement":[
                  {"Effect":"Deny","Principal":"*","Action":["s3:GetBucketPolicy","s3:PutBucketPolicy",
                   "s3:DeleteBucketPolicy","s3:GetBucketTagging"],"Resource":"arn:aws:s3:::%s"}
                ]}""".formatted(bucket);
        given()
                .header("Authorization", EnforcementFixtures.auth(account, "s3"))
                .contentType("application/json")
                .body(denyAll)
        .when()
                .put("/" + bucket + "?policy")
        .then()
                .statusCode(200);

        given()
                .header("Authorization", EnforcementFixtures.auth(account, "s3"))
        .when()
                .get("/" + bucket + "?policy")
        .then()
                .statusCode(200)
                .body(containsString("s3:GetBucketTagging"));
        given()
                .header("Authorization", EnforcementFixtures.auth(account, "s3"))
                .contentType("application/json")
                .body(denyAll)
        .when()
                .put("/" + bucket + "?policy")
        .then()
                .statusCode(200);
        given()
                .header("Authorization", EnforcementFixtures.auth(account, "s3"))
        .when()
                .get("/" + bucket + "?tagging")
        .then()
                .statusCode(403)
                .body("Error.Code", equalTo("AccessDenied"));

        attachScpDeny(unitId, "s3:GetBucketPolicy");
        given()
                .header("Authorization", EnforcementFixtures.auth(account, "s3"))
        .when()
                .get("/" + bucket + "?policy")
        .then()
                .statusCode(403)
                .body("Error.Code", equalTo("AccessDenied"));

        given()
                .header("Authorization", EnforcementFixtures.auth(account, "s3"))
        .when()
                .delete("/" + bucket + "?policy")
        .then()
                .statusCode(204);
    }

    /** An organization with SCPs enabled on its root, and an OU under it. */
    private String memberUnit() {
        organizations.request(MANAGEMENT, "CreateOrganization", "{\"FeatureSet\":\"ALL\"}")
                .post("/").then().statusCode(200);
        // A new root has no policy types enabled, and FullAWSAccess is already attached, so enabling them denies
        // nothing on its own.
        organizations.request(MANAGEMENT, "EnablePolicyType", "{\"RootId\":\"" + rootId()
                + "\",\"PolicyType\":\"SERVICE_CONTROL_POLICY\"}").post("/").then().statusCode(200);
        return organizations.createOu(MANAGEMENT, rootId(), "workloads");
    }

    private String rootId() {
        return organizations.request(MANAGEMENT, "ListRoots", "{}")
                .post("/").then().statusCode(200).extract().jsonPath().getString("Roots[0].Id");
    }

    /** An SCP denying {@code action} on every resource, attached to the OU. */
    private void attachScpDeny(String unitId, String action) {
        String content = "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Deny\","
                + "\"Action\":\"" + action + "\",\"Resource\":\"*\"}]}";
        String policyId = organizations.request(MANAGEMENT, "CreatePolicy",
                "{\"Name\":\"deny-" + System.nanoTime() + "\",\"Type\":\"SERVICE_CONTROL_POLICY\","
                        + "\"Description\":\"deny " + action + "\",\"Content\":" + quoted(content) + "}")
                .post("/").then().statusCode(200).extract().jsonPath()
                .getString("Policy.PolicySummary.Id");
        organizations.request(MANAGEMENT, "AttachPolicy", "{\"PolicyId\":\"" + policyId
                + "\",\"TargetId\":\"" + unitId + "\"}").post("/").then().statusCode(200);
        detachments.add(() -> {
            organizations.request(MANAGEMENT, "DetachPolicy", "{\"PolicyId\":\"" + policyId
                    + "\",\"TargetId\":\"" + unitId + "\"}").post("/");
            organizations.request(MANAGEMENT, "DeletePolicy",
                    "{\"PolicyId\":\"" + policyId + "\"}").post("/");
        });
    }

    private static String quoted(String json) {
        return "\"" + json.replace("\\", "\\\\").replace("\"", "\\\"") + "\"";
    }
}
