package io.floci.aws.services.iam;

import io.floci.aws.core.common.IamEnforcementFilter;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testutil.LogCapture;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.response.ValidatableResponse;
import io.restassured.specification.RequestSpecification;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.UUID;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.startsWith;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Verifies that, with {@code iam.enforcement-enabled=true}, STS AssumeRole honors the target role's
 * trust policy: a caller the trust policy permits succeeds; one it does not is denied; and a role
 * that does not exist is denied.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class AssumeRoleTrustPolicyIntegrationTest {

    /** The session name every request here opens, which the ARN assertions read rather than respell. */
    private static final String SESSION = "sx";

    private static final String ACCOUNT_A = "111111111111";
    private static final String ACCOUNT_B = "222222222222";
    private static final String ACCOUNT_C = "333333333333";

    private static final String TRUST_ALLOW_A = "{\"Version\":\"2012-10-17\",\"Statement\":[{"
            + "\"Effect\":\"Allow\",\"Principal\":{\"AWS\":\"arn:aws:iam::" + ACCOUNT_A + ":root\"},"
            + "\"Action\":\"sts:AssumeRole\"}]}";

    private static String auth(String account, String service) {
        return "AWS4-HMAC-SHA256 Credential=" + account + "/20260215/us-east-1/" + service
                + "/aws4_request, SignedHeaders=host, Signature=abc";
    }

    private static void createRoleInB(String roleName) {
        createRole(ACCOUNT_B, roleName, TRUST_ALLOW_A);
    }

    private static void createRole(String accountId, String roleName, String trustPolicyDocument) {
        given()
            .contentType("application/x-www-form-urlencoded")
            .formParam("Action", "CreateRole")
            .formParam("RoleName", roleName)
            .formParam("AssumeRolePolicyDocument", trustPolicyDocument)
            .header("Authorization", auth(accountId, "iam"))
        .when().post("/")
        .then().statusCode(200);
    }

    /** AssumeRole of {@code roleArn}, signed by {@code account}'s root. */
    private static ValidatableResponse assumeRole(String account, String roleArn) {
        return assumeRequest(account, roleArn).when().post("/").then();
    }

    private static RequestSpecification assumeRequest(String account, String roleArn) {
        return given()
            .contentType("application/x-www-form-urlencoded")
            .formParam("Action", "AssumeRole")
            .formParam("RoleArn", roleArn)
            .formParam("RoleSessionName", SESSION)
            .header("Authorization", auth(account, "sts"));
    }

    /** The lines {@code source} logs naming {@code roleArn} while {@code request} runs. */
    private static List<String> loggedFor(Class<?> source, String roleArn, Runnable request) {
        return LogCapture.formatted(source, request).stream().filter(line -> line.contains(roleArn)).toList();
    }

    @Test
    void permittedCallerCanAssumeRole() {
        String role = "trust-ok-" + UUID.randomUUID().toString().substring(0, 8);
        createRoleInB(role);

        given()
            .contentType("application/x-www-form-urlencoded")
            .formParam("Action", "AssumeRole")
            .formParam("RoleArn", "arn:aws:iam::" + ACCOUNT_B + ":role/" + role)
            .formParam("RoleSessionName", SESSION)
            .header("Authorization", auth(ACCOUNT_A, "sts"))
        .when().post("/")
        .then().statusCode(200)
            .body("AssumeRoleResponse.AssumeRoleResult.Credentials.AccessKeyId", startsWith("ASIA"));
    }

    @Test
    void alternatePartitionArnKeepsTheStoredRolePartitionInSessionIdentity() {
        String role = "trust-partition-" + UUID.randomUUID().toString().substring(0, 8);
        createRoleInB(role);

        String accessKeyId = given()
            .contentType("application/x-www-form-urlencoded")
            .formParam("Action", "AssumeRole")
            .formParam("RoleArn", "arn:aws-cn:iam::" + ACCOUNT_B + ":role/" + role)
            .formParam("RoleSessionName", SESSION)
            .header("Authorization", auth(ACCOUNT_A, "sts"))
        .when().post("/")
        .then().statusCode(200)
            .body("AssumeRoleResponse.AssumeRoleResult.Credentials.AccessKeyId", startsWith("ASIA"))
            .body("AssumeRoleResponse.AssumeRoleResult.AssumedRoleUser.Arn",
                    containsString("arn:aws:sts::" + ACCOUNT_B + ":assumed-role/" + role + "/" + SESSION))
            .extract().path("AssumeRoleResponse.AssumeRoleResult.Credentials.AccessKeyId");

        given()
            .contentType("application/x-www-form-urlencoded")
            .formParam("Action", "GetCallerIdentity")
            .header("Authorization", auth(accessKeyId, "sts"))
        .when().post("/")
        .then().statusCode(200)
            .body("GetCallerIdentityResponse.GetCallerIdentityResult.Arn",
                    containsString("arn:aws:sts::" + ACCOUNT_B + ":assumed-role/" + role + "/" + SESSION));
    }

    @Test
    void requestedPartitionCannotChangeCallerPrincipalForLaterTrustChecks() {
        String firstRole = "trust-source-" + UUID.randomUUID().toString().substring(0, 8);
        String protectedRole = "trust-target-" + UUID.randomUUID().toString().substring(0, 8);
        String sessionName = "partition-spoof";
        createRoleInB(firstRole);

        String forgedPrincipal = "arn:aws-cn:sts::" + ACCOUNT_B + ":assumed-role/" + firstRole + "/" + sessionName;
        String targetTrust = "{\"Version\":\"2012-10-17\",\"Statement\":[{"
                + "\"Effect\":\"Allow\",\"Principal\":{\"AWS\":\"" + forgedPrincipal + "\"},"
                + "\"Action\":\"sts:AssumeRole\"}]}";
        createRole(ACCOUNT_C, protectedRole, targetTrust);

        String accessKeyId = given()
            .contentType("application/x-www-form-urlencoded")
            .formParam("Action", "AssumeRole")
            .formParam("RoleArn", "arn:aws-cn:iam::" + ACCOUNT_B + ":role/" + firstRole)
            .formParam("RoleSessionName", sessionName)
            .header("Authorization", auth(ACCOUNT_A, "sts"))
        .when().post("/")
        .then().statusCode(200)
            .body("AssumeRoleResponse.AssumeRoleResult.AssumedRoleUser.Arn",
                    containsString("arn:aws:sts::" + ACCOUNT_B + ":assumed-role/" + firstRole + "/" + sessionName))
            .extract().path("AssumeRoleResponse.AssumeRoleResult.Credentials.AccessKeyId");

        given()
            .contentType("application/x-www-form-urlencoded")
            .formParam("Action", "AssumeRole")
            .formParam("RoleArn", "arn:aws:iam::" + ACCOUNT_C + ":role/" + protectedRole)
            .formParam("RoleSessionName", "second-session")
            .header("Authorization", auth(accessKeyId, "sts"))
        .when().post("/")
        .then().statusCode(403)
            .body(containsString("AccessDenied"));
    }

    @Test
    void unauthorizedCallerIsDenied() {
        String role = "trust-deny-" + UUID.randomUUID().toString().substring(0, 8);
        createRoleInB(role);

        given()
            .contentType("application/x-www-form-urlencoded")
            .formParam("Action", "AssumeRole")
            .formParam("RoleArn", "arn:aws:iam::" + ACCOUNT_B + ":role/" + role)
            .formParam("RoleSessionName", SESSION)
            .header("Authorization", auth(ACCOUNT_C, "sts"))
        .when().post("/")
        .then().statusCode(403)
            .body(containsString("AccessDenied"))
            // AWS prefixes the denial with the caller and names the action and resource.
            .body(containsString("User: "))
            .body(containsString("is not authorized to perform: sts:AssumeRole on resource: "
                    + "arn:aws:iam::" + ACCOUNT_B + ":role/" + role));
    }

    /**
     * A caller of another account the trust policy does not name is refused, and logged, by IAM enforcement before
     * STS reads the trust policy; the role's own account root, which enforcement lets act in its account, is refused
     * and logged by STS.
     */
    @Test
    void aTrustPolicysRefusalIsLogged() {
        String role = "trust-log-" + UUID.randomUUID().toString().substring(0, 8);
        String roleArn = "arn:aws:iam::" + ACCOUNT_B + ":role/" + role;
        createRoleInB(role);

        List<String> anotherAccount = loggedFor(IamEnforcementFilter.class, roleArn,
                () -> assumeRole(ACCOUNT_C, roleArn).statusCode(403));
        List<String> theRolesAccount = loggedFor(StsQueryHandler.class, roleArn,
                () -> assumeRole(ACCOUNT_B, roleArn).statusCode(403));

        assertEquals(List.of("IAM enforcement DENY: akid=" + ACCOUNT_C + " caller=arn:aws:iam::" + ACCOUNT_C
                + ":root action=sts:AssumeRole resource=" + roleArn), anotherAccount);
        assertEquals(List.of("IAM trust policy DENY: caller=arn:aws:iam::" + ACCOUNT_B
                + ":root action=sts:AssumeRole role=" + roleArn), theRolesAccount);
    }

    /**
     * The tagging a request asks for is a trust policy's to allow too, and a refusal of it is logged naming the action
     * refused, {@code sts:TagSession}, not the assume.
     */
    @Test
    void aTrustPolicysRefusalOfTheTaggingIsLoggedForTheTagging() {
        String role = "trust-tag-log-" + UUID.randomUUID().toString().substring(0, 8);
        String roleArn = "arn:aws:iam::" + ACCOUNT_B + ":role/" + role;
        createRole(ACCOUNT_B, role, "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\","
                + "\"Principal\":{\"AWS\":\"arn:aws:iam::" + ACCOUNT_B + ":root\"},\"Action\":\"sts:AssumeRole\"}]}");

        List<String> logged = loggedFor(StsQueryHandler.class, roleArn, () -> assumeRequest(ACCOUNT_B, roleArn)
            .formParam("Tags.member.1.Key", "Project")
            .formParam("Tags.member.1.Value", "blue")
        .when().post("/")
        .then().statusCode(403)
            .body(containsString("is not authorized to perform: sts:TagSession on resource: " + roleArn)));

        assertEquals(List.of("IAM trust policy DENY: caller=arn:aws:iam::" + ACCOUNT_B
                + ":root action=sts:TagSession role=" + roleArn), logged);
    }

    /** A role that does not exist is refused by STS, which logs that it does not exist. */
    @Test
    void anUnknownRolesRefusalIsLogged() {
        String roleArn = "arn:aws:iam::" + ACCOUNT_B + ":role/never-created-"
                + UUID.randomUUID().toString().substring(0, 8);

        List<String> logged = loggedFor(StsQueryHandler.class, roleArn, () -> assumeRole(ACCOUNT_B, roleArn)
                .statusCode(403)
                .body(containsString("is not authorized to perform: sts:AssumeRole on resource: " + roleArn)));

        assertEquals(List.of("STS DENY: caller=arn:aws:iam::" + ACCOUNT_B + ":root action=sts:AssumeRole role="
                + roleArn + ", which does not exist"), logged);
    }

    /** A role found by its name but at another path than the ARN gives is logged as the role it does not match. */
    @Test
    void aRoleTheArnDoesNotMatchIsLoggedWithTheRoleItFound() {
        String role = "trust-path-" + UUID.randomUUID().toString().substring(0, 8);
        String requested = "arn:aws:iam::" + ACCOUNT_B + ":role/" + role;
        given()
            .contentType("application/x-www-form-urlencoded")
            .formParam("Action", "CreateRole")
            .formParam("RoleName", role)
            .formParam("Path", "/team/")
            .formParam("AssumeRolePolicyDocument", TRUST_ALLOW_A)
            .header("Authorization", auth(ACCOUNT_B, "iam"))
        .when().post("/")
        .then().statusCode(200);

        List<String> logged = loggedFor(StsQueryHandler.class, requested,
                () -> assumeRole(ACCOUNT_B, requested).statusCode(403));

        assertEquals(List.of("STS DENY: caller=arn:aws:iam::" + ACCOUNT_B + ":root action=sts:AssumeRole role="
                + requested + ", which does not match the role arn:aws:iam::" + ACCOUNT_B + ":role/team/" + role),
                logged);
    }

    @Test
    void unknownRoleIsDenied() {
        String roleArn = "arn:aws:iam::" + ACCOUNT_B + ":role/never-created-"
                + UUID.randomUUID().toString().substring(0, 8);
        given()
            .contentType("application/x-www-form-urlencoded")
            .formParam("Action", "AssumeRole")
            .formParam("RoleArn", roleArn)
            .formParam("RoleSessionName", SESSION)
            .header("Authorization", auth(ACCOUNT_C, "sts"))
        .when().post("/")
        .then().statusCode(403)
            .body(containsString("<Code>AccessDenied</Code>"))
            .body(containsString("is not authorized to perform: sts:AssumeRole on resource: " + roleArn));
    }
}
