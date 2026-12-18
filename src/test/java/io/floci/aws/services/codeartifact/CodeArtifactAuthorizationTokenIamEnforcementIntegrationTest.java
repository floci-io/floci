package io.floci.aws.services.codeartifact;

import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.EnforcementFixtures.Session;
import io.floci.aws.testing.EnforcementFixtures.UserCredentials;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.path.xml.XmlPath;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import java.net.URI;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.floci.aws.testing.EnforcementFixtures.statement;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.notNullValue;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * GetAuthorizationToken under enforcement, as the AWS CodeArtifact user guide describes it: "Both the
 * sts:GetServiceBearerToken and the codeartifact:GetAuthorizationToken permissions are required to call the
 * CodeArtifact GetAuthorizationToken API", and "While sts:GetServiceBearerToken can be added to a CodeArtifact domain
 * resource policy, the permission will have no effect in that policy". Its example policies grant the STS action only
 * to CodeArtifact ({@code sts:AWSServiceName}) and limit the lifetime of a token with {@code sts:DurationSeconds}.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class CodeArtifactAuthorizationTokenIamEnforcementIntegrationTest {

    private static final String ADMIN = "test";
    /** The account's root user, whose key is its account ID. */
    private static final String ROOT = "000000000000";
    private static final String GET_TOKEN = statement("Allow", "codeartifact:GetAuthorizationToken", "*");
    /** As the guide's example policies and AWS's managed policies grant it. */
    private static final String BEARER_TOKEN_FOR_CODEARTIFACT = """
            {"Effect":"Allow","Action":"sts:GetServiceBearerToken","Resource":"*",
             "Condition":{"StringEquals":{"sts:AWSServiceName":"codeartifact.amazonaws.com"}}}""";
    /** The guide's "Limit token lifetime between 15 minutes and 1 hour" example. */
    private static final String BEARER_TOKEN_FOR_AN_HOUR = """
            {"Effect":"Allow","Action":"sts:GetServiceBearerToken","Resource":"*",
             "Condition":{"NumericLessThanEquals":{"sts:DurationSeconds":3600},
                          "StringEquals":{"sts:AWSServiceName":"codeartifact.amazonaws.com"}}}""";

    @TestHTTPResource("/")
    static URI baseUri;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @Test
    void aTokenNeedsTheBearerTokenActionBesideCodeArtifactsOwn() {
        String domain = domain();
        UserCredentials withoutBearer = user(GET_TOKEN);
        UserCredentials withBearer = user(GET_TOKEN, BEARER_TOKEN_FOR_CODEARTIFACT);

        token(withoutBearer, domain, null)
                .statusCode(403)
                .body(containsString("sts:GetServiceBearerToken"));
        token(withBearer, domain, null)
                .statusCode(200)
                .body("authorizationToken", notNullValue());
    }

    @Test
    void theBearerTokenActionIsGrantedForCodeArtifactAlone() {
        String domain = domain();
        UserCredentials forAnotherService = user(GET_TOKEN, BEARER_TOKEN_FOR_CODEARTIFACT.replace(
                "codeartifact.amazonaws.com", "ecr-public.amazonaws.com"));

        token(forAnotherService, domain, null)
                .statusCode(403)
                .body(containsString("sts:GetServiceBearerToken"));
    }

    @Test
    void aPolicyLimitsTheLifetimeOfATokenByTheDurationItAsksFor() {
        String domain = domain();
        UserCredentials user = user(GET_TOKEN, BEARER_TOKEN_FOR_AN_HOUR);

        token(user, domain, "3600").statusCode(200);
        token(user, domain, "900").statusCode(200);
        // "Users will also be able to create a token that lasts the duration of their role's temporary credentials by
        // specifying 0 for --durationSeconds."
        token(user, domain, "0").statusCode(200);
        token(user, domain, "7200")
                .statusCode(403)
                .body(containsString("sts:GetServiceBearerToken"));
        // A request asking for no duration carries no sts:DurationSeconds, which a numeric condition does not match.
        token(user, domain, null).statusCode(403);
    }

    /**
     * The key holds the duration the token is issued for: the first of a repeated {@code duration}, which is the one
     * the handler binds, and none for a blank one, which the handler takes for none.
     */
    @Test
    void theKeyHoldsTheDurationTheTokenIsIssuedFor() {
        String domain = domain();
        UserCredentials anyAnHour = user(GET_TOKEN, BEARER_TOKEN_FOR_AN_HOUR.replace("\"NumericLessThanEquals\"",
                "\"ForAnyValue:NumericLessThanEquals\""));
        UserCredentials noDuration = user(GET_TOKEN, """
                {"Effect":"Allow","Action":"sts:GetServiceBearerToken","Resource":"*",
                 "Condition":{"Null":{"sts:DurationSeconds":"true"}}}""");

        given()
                .header("Authorization", auth(anyAnHour.accessKeyId(), "codeartifact"))
                .queryParam("domain", domain)
                .queryParam("duration", "7200", "900")
        .when()
                .post("/v1/authorization-token")
        .then()
                .statusCode(403)
                .body(containsString("sts:GetServiceBearerToken"));
        token(noDuration, domain, "").statusCode(200);
        token(noDuration, domain, null).statusCode(200);
        token(noDuration, domain, "900").statusCode(403);
    }

    @Test
    void aDomainPolicyGrantingTheBearerTokenActionHasNoEffect() {
        String domain = domain();
        String userName = userName();
        UserCredentials user = namedUser(userName, GET_TOKEN);
        String userArn = "arn:aws:iam::000000000000:user/" + userName;
        given()
                .header("Authorization", auth(ADMIN, "codeartifact"))
                .contentType("application/json")
                .body("{\"domain\":\"" + domain + "\",\"policyDocument\":" + quoted("""
                        {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Principal":{"AWS":"%s"},
                         "Action":["sts:GetServiceBearerToken","codeartifact:GetAuthorizationToken"],"Resource":"*"}]}
                        """.formatted(userArn)) + "}")
        .when()
                .put("/v1/domain/permissions/policy")
        .then()
                .statusCode(200);

        token(user, domain, null)
                .statusCode(403)
                .body(containsString("sts:GetServiceBearerToken"));
    }

    /** The user guide: "Root users cannot call GetAuthorizationToken." */
    @Test
    void theRootUserCannotGetAToken() {
        String domain = domain();

        given()
                .header("Authorization", auth(ROOT, "codeartifact"))
                .queryParam("domain", domain)
        .when()
                .post("/v1/authorization-token")
        .then()
                .statusCode(403)
                .body("__type", equalTo("AccessDeniedException"))
                .body("message", equalTo("Root users cannot call GetAuthorizationToken."));
    }

    /**
     * The user guide: "If login or get-authorization-token is called while assuming a role, you can configure the
     * lifetime of the token to be equal to the remaining time in the session duration of the role by setting the
     * value of --duration-seconds to 0."
     */
    @Test
    void aZeroDurationAskedForInARoleSessionLastsAsLongAsTheSession() {
        String domain = domain();
        String role = EnforcementFixtures.createRole(cleanup, baseUri.getPort(), ROOT, "/", "token-role-"
                + UUID.randomUUID().toString().substring(0, 8), "{\"Version\":\"2012-10-17\",\"Statement\":["
                + GET_TOKEN + "," + BEARER_TOKEN_FOR_CODEARTIFACT + "]}");
        Session session = EnforcementFixtures.assumeRole(baseUri.getPort(), ROOT, role);
        long now = Instant.now().getEpochSecond();

        long expiration = given()
                .header("Authorization", auth(session.accessKeyId(), "codeartifact"))
                .header("X-Amz-Security-Token", session.sessionToken())
                .queryParam("domain", domain)
                .queryParam("duration", "0")
        .when()
                .post("/v1/authorization-token")
        .then()
                .statusCode(200)
                .extract().jsonPath().getLong("expiration");
        // AssumeRole's session lasts an hour when the request asks for no duration.
        assertTrue(expiration > now + 3500 && expiration <= now + 3605, "expires in " + (expiration - now));
    }

    /**
     * The STS API reference keeps a federated user's session from STS's operations but three, "You cannot call any AWS
     * STS operations except GetCallerIdentity, GetScopedCredentials, or GetDelegatedAccessToken.", and
     * sts:GetServiceBearerToken is no STS operation: the session gets a token its policies allow.
     */
    @Test
    void aFederatedUsersSessionGetsATokenItsPoliciesAllow() {
        String domain = domain();
        String statements = GET_TOKEN + "," + BEARER_TOKEN_FOR_CODEARTIFACT;
        UserCredentials issuer = user(GET_TOKEN, BEARER_TOKEN_FOR_CODEARTIFACT,
                statement("Allow", "sts:GetFederationToken", "*"));
        XmlPath credentials = given().header("Authorization", auth(issuer.accessKeyId(), "sts"))
                .formParam("Action", "GetFederationToken").formParam("Name", "token-federated")
                .formParam("Policy", "{\"Version\":\"2012-10-17\",\"Statement\":[" + statements + "]}")
                .post("/").then().statusCode(200).extract().xmlPath();
        String prefix = "GetFederationTokenResponse.GetFederationTokenResult.Credentials.";

        given()
                .header("Authorization", auth(credentials.getString(prefix + "AccessKeyId"), "codeartifact"))
                .header("X-Amz-Security-Token", credentials.getString(prefix + "SessionToken"))
                .queryParam("domain", domain)
        .when()
                .post("/v1/authorization-token")
        .then()
                .statusCode(200)
                .body("authorizationToken", notNullValue());
    }

    private ValidatableResponse token(UserCredentials user, String domain, String duration) {
        return given()
                .header("Authorization", auth(user.accessKeyId(), "codeartifact"))
                .queryParam("domain", domain)
                .queryParams(duration == null ? Map.of() : Map.of("duration", duration))
        .when()
                .post("/v1/authorization-token")
        .then();
    }

    private String domain() {
        String domain = "token-" + UUID.randomUUID().toString().substring(0, 8);
        given().header("Authorization", auth(ADMIN, "codeartifact")).contentType("application/json").body("{}")
        .when().post("/v1/domain?domain=" + domain)
        .then().statusCode(200);
        cleanup.register(() -> given().header("Authorization", auth(ADMIN, "codeartifact"))
                .delete("/v1/domain?domain=" + domain));
        return domain;
    }

    private UserCredentials user(String... statements) {
        return namedUser(userName(), statements);
    }

    private UserCredentials namedUser(String userName, String... statements) {
        UserCredentials user = EnforcementFixtures.createUser(cleanup, baseUri.getPort(), auth(ADMIN, "iam"),
                userName);
        EnforcementFixtures.putUserPolicy(baseUri.getPort(), auth(ADMIN, "iam"), userName, "Tokens",
                "{\"Version\":\"2012-10-17\",\"Statement\":[" + String.join(",", statements) + "]}");
        return user;
    }

    private static String userName() {
        return "token-user-" + UUID.randomUUID().toString().substring(0, 8);
    }

    private static String quoted(String json) {
        return "\"" + json.strip().replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "") + "\"";
    }
}
