package io.floci.aws.services.iam;

import io.floci.aws.core.common.Base64Url;
import io.floci.aws.testing.CognitoRequests;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.RestAssured;
import io.restassured.path.xml.XmlPath;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import java.nio.charset.StandardCharsets;
import java.util.Base64;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.floci.aws.testing.EnforcementFixtures.createRole;
import static io.floci.aws.testing.EnforcementFixtures.policyOf;
import static io.floci.aws.testing.EnforcementFixtures.statement;
import static io.floci.aws.testing.EnforcementFixtures.uniqueName;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;

/** The basic (classic) flow with IAM enforced: an identity pool's token, exchanged at STS for a role's session. */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class StsIdentityPoolTokenIntegrationTest {

    private static final String ACCOUNT = "615243342516";
    private static final String OTHER_ACCOUNT = "615243342517";
    private static final String ISSUER = "cognito-identity.amazonaws.com";
    private static final String RESULT = "AssumeRoleWithWebIdentityResponse.AssumeRoleWithWebIdentityResult.";

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    private String poolId;
    private String identityId;
    private String token;

    @BeforeEach
    void createPoolWithAGuest() {
        poolId = cognito("CreateIdentityPool", """
                {"IdentityPoolName":"sts","AllowUnauthenticatedIdentities":true,"AllowClassicFlow":true}""")
                .statusCode(200).extract().path("IdentityPoolId");
        cleanup.register(() -> cognito("DeleteIdentityPool", "{\"IdentityPoolId\":\"" + poolId + "\"}"));
        identityId = cognito("GetId", "{\"IdentityPoolId\":\"" + poolId + "\"}")
                .statusCode(200).extract().path("IdentityId");
        token = cognito("GetOpenIdToken", "{\"IdentityId\":\"" + identityId + "\"}")
                .statusCode(200).extract().path("Token");
    }

    @Test
    void theSessionActsAsItsIdentityEvenOnceThePoolIsGone() {
        String role = role("sub", identityId);
        cognito("DeleteIdentityPool", "{\"IdentityPoolId\":\"" + poolId + "\"}").statusCode(200);

        XmlPath session = assume(role, token).statusCode(200)
                .body(RESULT + "SubjectFromWebIdentityToken", equalTo(identityId))
                .body(RESULT + "Audience", equalTo(poolId))
                .extract().xmlPath();

        // The role allows the objects under the identity's own id: one is not found, another's is refused.
        read(session, identityId).statusCode(404);
        read(session, "us-east-1:00000000-0000-4000-8000-000000000000").statusCode(403);
    }

    @Test
    void refusesATokenTheTrustPolicyDoesNotAdmit() {
        refused(assume(role("sub", "us-east-1:00000000-0000-4000-8000-000000000000"), token), 403, "AccessDenied");
        refused(assume(role("amr", "authenticated"), token), 403, "AccessDenied");
        assume(role("amr", "unauthenticated"), token).statusCode(200);
    }

    @Test
    void refusesATokenChangedAfterItWasSigned() {
        String[] parts = token.split("\\.");
        String claims = new String(Base64.getUrlDecoder().decode(parts[1]), StandardCharsets.UTF_8);
        String changed = Base64Url.encode(claims.replace("\"unauthenticated\"", "\"authenticated\""));

        refused(assume(role("amr", "authenticated"), parts[0] + "." + changed + "." + parts[2]), 400,
                "InvalidIdentityToken");
    }

    @Test
    void aRoleOfAnotherAccountHasToNameThePool() {
        refused(assume(roleTrusting(OTHER_ACCOUNT, """
                "ForAnyValue:StringLike":{"%1$s:amr":"unauthenticated"}""".formatted(ISSUER)), token), 403,
                "AccessDenied");
        assume(roleTrusting(ACCOUNT, """
                "ForAnyValue:StringLike":{"%1$s:amr":"unauthenticated"}""".formatted(ISSUER)), token).statusCode(200);
        assume(roleTrusting(OTHER_ACCOUNT, """
                "StringEquals":{"%1$s:aud":"%2$s"}""".formatted(ISSUER, poolId)), token).statusCode(200);
    }

    private String roleTrusting(String account, String condition) {
        return createRole(cleanup, RestAssured.port, account, "/", uniqueName("identity-pool"), policyOf("""
                {"Effect":"Allow","Principal":{"Federated":"%s"},"Action":"sts:AssumeRoleWithWebIdentity",
                 "Condition":{%s}}""".formatted(ISSUER, condition)),
                policyOf(statement("Allow", "s3:ListBucket", "*")));
    }

    private String role(String key, String value) {
        String trust = policyOf("""
                {"Effect":"Allow","Principal":{"Federated":"%1$s"},"Action":"sts:AssumeRoleWithWebIdentity",
                 "Condition":{"StringEquals":{"%1$s:aud":"%2$s"},"ForAnyValue:StringLike":{"%1$s:%3$s":"%4$s"}}}"""
                .formatted(ISSUER, poolId, key, value));
        return createRole(cleanup, RestAssured.port, ACCOUNT, "/", uniqueName("identity-pool"), trust, policyOf(
                statement("Allow", "s3:GetObject", "arn:aws:s3:::absent-identity-bucket/${" + ISSUER + ":sub}/*")
                        + "," + statement("Allow", "s3:ListBucket", "*")));
    }

    private static ValidatableResponse assume(String roleArn, String token) {
        return given().formParam("Action", "AssumeRoleWithWebIdentity").formParam("Version", "2011-06-15")
                .formParam("RoleArn", roleArn).formParam("RoleSessionName", "guest")
                .formParam("WebIdentityToken", token).post("/").then();
    }

    private static void refused(ValidatableResponse response, int status, String code) {
        response.statusCode(status).body("ErrorResponse.Error.Code", equalTo(code));
    }

    private static ValidatableResponse read(XmlPath session, String owner) {
        return given().header("Authorization", auth(session.getString(RESULT + "Credentials.AccessKeyId"), "s3"))
                .header("X-Amz-Security-Token", session.getString(RESULT + "Credentials.SessionToken"))
                .get("/absent-identity-bucket/{owner}/a.txt", owner).then();
    }

    private static ValidatableResponse cognito(String action, String body) {
        return CognitoRequests.identityPools(ACCOUNT, action, body);
    }
}
