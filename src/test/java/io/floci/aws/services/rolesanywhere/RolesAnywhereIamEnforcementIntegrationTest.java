package io.floci.aws.services.rolesanywhere;

import io.floci.aws.testing.DmsTestCertificate;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.extension.AfterAllCallback;
import org.junit.jupiter.api.extension.RegisterExtension;

import java.net.URI;
import java.util.UUID;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;

/**
 * Verifies IAM enforcement for Roles Anywhere: requests without a policy are denied,
 * resource-scoped grants allow the matching ARN and deny others, {@code iam:PassRole}
 * is required on profile {@code roleArns}, and {@code aws:RequestTag}/{@code aws:ResourceTag}
 * conditions are enforced.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class RolesAnywhereIamEnforcementIntegrationTest {

    private static final String ACCOUNT = "741686000099";
    private static final String ROLE_ARN = "arn:aws:iam::" + ACCOUNT + ":role/RolesAnywhereDemoRole";
    private static final String TEST_CERTIFICATE_PEM_JSON = DmsTestCertificate.PEM_JSON;

    @TestHTTPResource("/")
    URI baseUri;

    private final PartitionCleanup cleanup = new PartitionCleanup();

    @RegisterExtension
    final AfterAllCallback classCleanup = cleanup::afterEach;

    private String deniedKey;
    private String anchorAId;
    private String anchorAArn;
    private String anchorBId;

    @BeforeAll
    void setUpFixtures() {
        anchorAId = createAnchor("AnchorA", "[{\"key\":\"team\",\"value\":\"payments\"}]");
        anchorAArn = "arn:aws:rolesanywhere:us-east-1:" + ACCOUNT + ":trust-anchor/" + anchorAId;
        anchorBId = createAnchor("AnchorB", "[{\"key\":\"team\",\"value\":\"other\"}]");
        deniedKey = userWithPolicy(null);
    }

    @Test
    void keyWithoutPolicyIsRefused() {
        given().header("Authorization", auth(deniedKey, "rolesanywhere"))
                .when().get("/trustanchor/" + anchorAId)
                .then().statusCode(403);

        given().header("Authorization", auth(deniedKey, "rolesanywhere"))
                .contentType("application/json")
                .body("{\"name\":\"DeniedAnchor\",\"source\":{\"sourceType\":\"CERTIFICATE_BUNDLE\","
                        + "\"sourceData\":{\"x509CertificateData\":\"" + TEST_CERTIFICATE_PEM_JSON + "\"}}}")
                .when().post("/trustanchors")
                .then().statusCode(403);
    }

    @Test
    void policyScopedToOneTrustAnchorAllowsThatAndRefusesAnother() {
        String key = userWithPolicy("""
                {"Version":"2012-10-17","Statement":[{
                  "Effect":"Allow",
                  "Action":"rolesanywhere:GetTrustAnchor",
                  "Resource":"%s"
                }]}
                """.formatted(anchorAArn));

        given().header("Authorization", auth(key, "rolesanywhere"))
                .when().get("/trustanchor/" + anchorAId)
                .then().statusCode(200)
                .body("trustAnchor.trustAnchorId", equalTo(anchorAId));

        given().header("Authorization", auth(key, "rolesanywhere"))
                .when().get("/trustanchor/" + anchorBId)
                .then().statusCode(403);
    }

    @Test
    void resourceTagConditionControlsRead() {
        String key = userWithPolicy("""
                {"Version":"2012-10-17","Statement":[{
                  "Effect":"Allow",
                  "Action":"rolesanywhere:GetTrustAnchor",
                  "Resource":"*",
                  "Condition":{"StringEquals":{"aws:ResourceTag/team":"payments"}}
                }]}
                """);

        given().header("Authorization", auth(key, "rolesanywhere"))
                .when().get("/trustanchor/" + anchorAId)
                .then().statusCode(200);

        given().header("Authorization", auth(key, "rolesanywhere"))
                .when().get("/trustanchor/" + anchorBId)
                .then().statusCode(403);
    }

    @Test
    void createProfileRequiresIamPassRole() {
        String withoutPassRole = userWithPolicy("""
                {"Version":"2012-10-17","Statement":[{
                  "Effect":"Allow",
                  "Action":"rolesanywhere:CreateProfile",
                  "Resource":"*"
                }]}
                """);
        String withPassRole = userWithPolicy("""
                {"Version":"2012-10-17","Statement":[
                  {"Effect":"Allow","Action":"rolesanywhere:CreateProfile","Resource":"*"},
                  {"Effect":"Allow","Action":"iam:PassRole","Resource":"%s"}
                ]}
                """.formatted(ROLE_ARN));

        String body = "{\"name\":\"PassRoleProfile\",\"roleArns\":[\"" + ROLE_ARN + "\"]}";
        given().header("Authorization", auth(withoutPassRole, "rolesanywhere"))
                .contentType("application/json")
                .body(body)
                .when().post("/profiles")
                .then().statusCode(403);

        String profileId = given().header("Authorization", auth(withPassRole, "rolesanywhere"))
                .contentType("application/json")
                .body(body)
                .when().post("/profiles")
                .then().statusCode(201)
                .extract().path("profile.profileId");
        cleanup.register(() -> given().port(baseUri.getPort())
                .header("Authorization", auth(ACCOUNT, "rolesanywhere"))
                .delete("/profile/" + profileId));
    }

    @Test
    void createTrustAnchorEnforcesRequestTagCondition() {
        String key = userWithPolicy("""
                {"Version":"2012-10-17","Statement":[
                  {"Effect":"Allow","Action":"rolesanywhere:CreateTrustAnchor","Resource":"*",
                   "Condition":{"StringEquals":{"aws:RequestTag/env":"prod"}}},
                  {"Effect":"Allow","Action":"rolesanywhere:TagResource","Resource":"*",
                   "Condition":{"StringEquals":{"aws:RequestTag/env":"prod"}}}
                ]}
                """);

        String allowedBody = "{\"name\":\"TaggedProd\",\"source\":{\"sourceType\":\"CERTIFICATE_BUNDLE\","
                + "\"sourceData\":{\"x509CertificateData\":\"" + TEST_CERTIFICATE_PEM_JSON + "\"}},"
                + "\"tags\":[{\"key\":\"env\",\"value\":\"prod\"}]}";
        String anchorId = given().header("Authorization", auth(key, "rolesanywhere"))
                .contentType("application/json")
                .body(allowedBody)
                .when().post("/trustanchors")
                .then().statusCode(201)
                .extract().path("trustAnchor.trustAnchorId");
        cleanup.register(() -> given().port(baseUri.getPort())
                .header("Authorization", auth(ACCOUNT, "rolesanywhere"))
                .delete("/trustanchor/" + anchorId));

        String deniedBody = "{\"name\":\"TaggedDev\",\"source\":{\"sourceType\":\"CERTIFICATE_BUNDLE\","
                + "\"sourceData\":{\"x509CertificateData\":\"" + TEST_CERTIFICATE_PEM_JSON + "\"}},"
                + "\"tags\":[{\"key\":\"env\",\"value\":\"dev\"}]}";
        given().header("Authorization", auth(key, "rolesanywhere"))
                .contentType("application/json")
                .body(deniedBody)
                .when().post("/trustanchors")
                .then().statusCode(403);
    }

    private String createAnchor(String name, String tagsJson) {
        String id = given().port(baseUri.getPort())
                .header("Authorization", auth(ACCOUNT, "rolesanywhere"))
                .contentType("application/json")
                .body("{\"name\":\"" + name + "\",\"source\":{\"sourceType\":\"CERTIFICATE_BUNDLE\","
                        + "\"sourceData\":{\"x509CertificateData\":\"" + TEST_CERTIFICATE_PEM_JSON + "\"}},\"tags\":" + tagsJson + "}")
                .when().post("/trustanchors")
                .then().statusCode(201)
                .extract().path("trustAnchor.trustAnchorId");
        cleanup.register(() -> given().port(baseUri.getPort())
                .header("Authorization", auth(ACCOUNT, "rolesanywhere"))
                .delete("/trustanchor/" + id));
        return id;
    }

    private String userWithPolicy(String policy) {
        String user = "rolesanywhere-iam-" + UUID.randomUUID();
        String key = EnforcementFixtures.createUser(cleanup, baseUri.getPort(), auth(ACCOUNT, "iam"), user)
                .accessKeyId();
        if (policy != null) {
            EnforcementFixtures.putUserPolicy(baseUri.getPort(), auth(ACCOUNT, "iam"), user, "rolesanywhere", policy);
        }
        return key;
    }
}
