package io.floci.aws.services.codeartifact;

import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.EnforcementFixtures.Session;
import io.floci.aws.testing.EnforcementFixtures.UserCredentials;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.response.ExtractableResponse;
import io.restassured.response.Response;
import io.restassured.response.ValidatableResponse;
import io.restassured.specification.RequestSpecification;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.UUID;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.floci.aws.testing.EnforcementFixtures.statement;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertAll;

/**
 * A package manager's reads of a repository's endpoint under enforcement, as the AWS CodeArtifact user guide's
 * permissions reference names what they need: "codeartifact:ReadFromRepository  Required to read from a repository
 * using a package manager client", on the repository. A read carries the token GetAuthorizationToken issued, and is
 * decided on the current policies of the caller it was issued to, so a token is revoked as the guide says it is: "you
 * must modify the user's policy to deny access, or delete the IAM user". A read a caller is allowed goes on to the
 * repository, which these tests leave uncreated, so it ends in 404 without starting a format's server.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class CodeArtifactPackageEndpointIamEnforcementIntegrationTest {

    private static final String ACCOUNT = "000000000000";
    private static final String ADMIN = "test";
    private static final String TOKEN = statement("Allow", "codeartifact:GetAuthorizationToken", "*") + ","
            + statement("Allow", "sts:GetServiceBearerToken", "*");
    private static final String READ = statement("Allow", "codeartifact:ReadFromRepository", "*");
    private static final String REPOSITORY = "packages";
    private static final String MAVEN = "/codeartifact/maven/%s/%s/a/b/1.0/b-1.0.jar";

    @TestHTTPResource("/")
    static URI baseUri;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @Test
    void aReadNeedsReadFromRepositoryOnTheRepository() {
        String domain = domain();
        UserCredentials reader = user(TOKEN, statement("Allow", "codeartifact:ReadFromRepository",
                repositoryArn(domain, REPOSITORY)));
        String readerToken = token(reader.accessKeyId(), domain);
        String userName = userName();
        String withoutRead = token(namedUser(userName, TOKEN).accessKeyId(), domain);

        mavenGet(readerToken, domain, REPOSITORY).statusCode(404);
        mavenGet(readerToken, domain, "other").statusCode(403);
        mavenGet(withoutRead, domain, REPOSITORY)
                .statusCode(403)
                .body(containsString("User: arn:aws:iam::" + ACCOUNT + ":user/" + userName
                        + " is not authorized to perform: codeartifact:ReadFromRepository on resource: "
                        + repositoryArn(domain, REPOSITORY)
                        + " because no identity-based policy allows the codeartifact:ReadFromRepository action"));
    }

    @Test
    void everyFormatChecksTheReadsItsTokenMakes() {
        String domain = domain();
        String reader = token(user(TOKEN, READ).accessKeyId(), domain);
        String withoutRead = token(user(TOKEN).accessKeyId(), domain);

        for (String token : new String[] {reader, withoutRead}) {
            int status = token.equals(reader) ? 404 : 403;
            assertAll(
                    () -> basic(token).when().get(MAVEN.formatted(domain, REPOSITORY)).then().statusCode(status),
                    () -> basic(token).when().head(MAVEN.formatted(domain, REPOSITORY)).then().statusCode(status),
                    () -> basic(token).when().get("/codeartifact/pypi/" + domain + "/" + REPOSITORY
                            + "/simple/requests/").then().statusCode(status),
                    () -> basic(token).when().get("/codeartifact/nuget/" + domain + "/" + REPOSITORY
                            + "/v3/index.json").then().statusCode(status),
                    () -> basic(token).when().get("/codeartifact/nuget/" + domain + "/" + REPOSITORY
                            + "/v3/package/newtonsoft.json/index.json").then().statusCode(status),
                    () -> basic(token).when().get("/codeartifact/nuget/" + domain + "/" + REPOSITORY
                            + "/v3/package/newtonsoft.json/13.0.1/newtonsoft.json.13.0.1.nupkg").then()
                            .statusCode(status),
                    // A cargo client sends its token bare, under no scheme.
                    () -> given().header("Authorization", token).when().get("/codeartifact/cargo/" + domain + "/"
                            + REPOSITORY + "/config.json").then().statusCode(status),
                    () -> given().header("Authorization", "Bearer " + token).when().get("/codeartifact/npm/"
                            + domain + "/" + REPOSITORY + "/left-pad").then().statusCode(status),
                    () -> given().header("Authorization", "Bearer " + token).when().head("/codeartifact/npm/"
                            + domain + "/" + REPOSITORY + "/left-pad").then().statusCode(status));
        }
    }

    @Test
    void aPolicyChangedSinceTheTokenWasIssuedDecidesItsNextRead() {
        String domain = domain();
        String userName = userName();
        String token = token(namedUser(userName, TOKEN, READ).accessKeyId(), domain);
        mavenGet(token, domain, REPOSITORY).statusCode(404);

        EnforcementFixtures.putUserPolicy(baseUri.getPort(), auth(ADMIN, "iam"), userName, "Deny",
                "{\"Version\":\"2012-10-17\",\"Statement\":["
                        + statement("Deny", "codeartifact:ReadFromRepository", "*") + "]}");

        mavenGet(token, domain, REPOSITORY)
                .statusCode(403)
                .body(containsString("with an explicit deny in an identity-based policy"));
    }

    /**
     * A deleted user's token reads nothing, not even what a domain policy grants that user by name, and neither does
     * it once another user takes the name.
     */
    @Test
    void aDeletedUsersTokenReadsNothing() {
        String domain = domain();
        String userName = userName();
        String token = token(namedUser(userName, TOKEN).accessKeyId(), domain);
        grantReadInDomainPolicy(domain, userName);
        mavenGet(token, domain, REPOSITORY).statusCode(404);

        EnforcementFixtures.removeUser(baseUri.getPort(), auth(ADMIN, "iam"), userName);
        mavenGet(token, domain, REPOSITORY).statusCode(403);

        namedUser(userName, TOKEN, READ);
        mavenGet(token, domain, REPOSITORY).statusCode(403);
    }

    /** A token stands for its user by the user's ID, so it goes on reading under the name the user was renamed to. */
    @Test
    void aRenamedUsersTokenGoesOnReading() {
        String domain = domain();
        String userName = userName();
        String token = token(namedUser(userName, TOKEN, READ).accessKeyId(), domain);
        String renamed = userName();
        iam("UpdateUser", "UserName", userName, "NewUserName", renamed);
        cleanup.register(() -> EnforcementFixtures.removeUser(baseUri.getPort(), auth(ADMIN, "iam"), renamed));

        mavenGet(token, domain, REPOSITORY).statusCode(404);
    }

    @Test
    void aDomainPolicyGrantsTheRead() {
        String domain = domain();
        String userName = userName();
        String token = token(namedUser(userName, TOKEN).accessKeyId(), domain);
        mavenGet(token, domain, REPOSITORY).statusCode(403);

        grantReadInDomainPolicy(domain, userName);

        mavenGet(token, domain, REPOSITORY).statusCode(404);
    }

    /** A read is decided on the caller's tags as they are at the read, not as they were when the token was issued. */
    @Test
    void aTagRemovedSinceTheTokenWasIssuedNoLongerGrantsTheRead() {
        String domain = domain();
        String userName = userName();
        String token = token(namedUser(userName, TOKEN, """
                {"Effect":"Allow","Action":"codeartifact:ReadFromRepository","Resource":"*",
                 "Condition":{"StringEquals":{"aws:PrincipalTag/team":"packages"}}}""").accessKeyId(), domain);
        iam("TagUser", "UserName", userName, "Tags.member.1.Key", "team", "Tags.member.1.Value", "packages");
        mavenGet(token, domain, REPOSITORY).statusCode(404);

        iam("UntagUser", "UserName", userName, "TagKeys.member.1", "team");

        mavenGet(token, domain, REPOSITORY).statusCode(403);
    }

    /** A read carries the connection it arrived on, so a policy refusing reads over plain HTTP refuses it. */
    @Test
    void aReadOverPlainHttpMatchesAPolicyRefusingIt() {
        String domain = domain();
        String token = token(user(TOKEN, READ, """
                {"Effect":"Deny","Action":"codeartifact:ReadFromRepository","Resource":"*",
                 "Condition":{"Bool":{"aws:SecureTransport":"false"}}}""").accessKeyId(), domain);

        assertAll(
                () -> mavenGet(token, domain, REPOSITORY).statusCode(403),
                () -> given().header("Authorization", "Bearer " + token)
                        .when().get("/codeartifact/npm/" + domain + "/" + REPOSITORY + "/left-pad")
                        .then().statusCode(403));
    }

    /** A token issued for a presigned request stands for the caller that signed it, as one signed in a header does. */
    @Test
    void aPresignedRequestsTokenIsDecidedOnItsSigner() {
        String domain = domain();
        String reader = presignedToken(user(TOKEN, READ).accessKeyId(), domain);
        String withoutRead = presignedToken(user(TOKEN).accessKeyId(), domain);

        mavenGet(reader, domain, REPOSITORY).statusCode(404);
        mavenGet(withoutRead, domain, REPOSITORY).statusCode(403);
    }

    @Test
    void aRoleSessionsTokenIsDecidedOnTheRolesPolicies() {
        String domain = domain();
        String reader = EnforcementFixtures.createRole(cleanup, baseUri.getPort(), ACCOUNT, "/",
                "reader-" + UUID.randomUUID().toString().substring(0, 8),
                "{\"Version\":\"2012-10-17\",\"Statement\":[" + TOKEN + "," + READ + "]}");
        String roleName = "no-read-" + UUID.randomUUID().toString().substring(0, 8);
        String withoutRead = EnforcementFixtures.createRole(cleanup, baseUri.getPort(), ACCOUNT, "/", roleName,
                "{\"Version\":\"2012-10-17\",\"Statement\":[" + TOKEN + "]}");

        mavenGet(sessionToken(reader, domain), domain, REPOSITORY).statusCode(404);
        mavenGet(sessionToken(withoutRead, domain), domain, REPOSITORY)
                .statusCode(403)
                .body(containsString("User: arn:aws:sts::" + ACCOUNT + ":assumed-role/" + roleName + "/"
                        + EnforcementFixtures.SESSION_NAME + " is not authorized to perform:"));
    }

    /** A role deleted and created again under its name is another role, which a token of the first stands for not. */
    @Test
    void aRoleCreatedAgainUnderItsNameIsNotTheRoleATokenWasIssuedFor() {
        String domain = domain();
        String roleName = "replaced-" + UUID.randomUUID().toString().substring(0, 8);
        String policy = "{\"Version\":\"2012-10-17\",\"Statement\":[" + TOKEN + "," + READ + "]}";
        String roleArn = EnforcementFixtures.createRole(cleanup, baseUri.getPort(), ACCOUNT, "/", roleName, policy);
        String token = sessionToken(roleArn, domain);
        mavenGet(token, domain, REPOSITORY).statusCode(404);

        EnforcementFixtures.removeRole(baseUri.getPort(), auth(ADMIN, "iam"), roleName);
        EnforcementFixtures.createRole(cleanup, baseUri.getPort(), ACCOUNT, "/", roleName, policy);

        mavenGet(token, domain, REPOSITORY).statusCode(403);
    }

    /**
     * GetSessionToken's credentials act as the user whose key minted them (STS API Reference, GetSessionToken,
     * "Permissions"), and so does a token issued with them: its reads are decided on that user's policies.
     */
    @Test
    void aTokenIssuedWithSessionCredentialsIsDecidedOnTheirUser() {
        String domain = domain();
        String userName = userName();
        UserCredentials user = namedUser(userName, TOKEN, READ);
        String token = sessionCredentialsToken(user, domain);
        mavenGet(token, domain, REPOSITORY).statusCode(404);

        EnforcementFixtures.putUserPolicy(baseUri.getPort(), auth(ADMIN, "iam"), userName, "Deny",
                "{\"Version\":\"2012-10-17\",\"Statement\":["
                        + statement("Deny", "codeartifact:ReadFromRepository", "*") + "]}");

        mavenGet(token, domain, REPOSITORY)
                .statusCode(403)
                .body(containsString("User: arn:aws:iam::" + ACCOUNT + ":user/" + userName
                        + " is not authorized to perform: codeartifact:ReadFromRepository"));
    }

    /** The legacy key's requests are not checked, and nor are the reads of a token it is issued. */
    @Test
    void aTokenTheUncheckedKeyIssuedReads() {
        String domain = domain();

        mavenGet(token(ADMIN, domain), domain, REPOSITORY).statusCode(404);
    }

    private String sessionToken(String roleArn, String domain) {
        Session session = EnforcementFixtures.assumeRole(baseUri.getPort(), ADMIN, roleArn);
        return token(session.accessKeyId(), session.sessionToken(), domain);
    }

    private static String sessionCredentialsToken(UserCredentials user, String domain) {
        ExtractableResponse<Response> issued = given()
                .header("Authorization", auth(user.accessKeyId(), "sts"))
                .formParam("Action", "GetSessionToken")
        .when()
                .post("/")
        .then()
                .statusCode(200)
                .extract();
        String credentials = "GetSessionTokenResponse.GetSessionTokenResult.Credentials.";
        return token(issued.path(credentials + "AccessKeyId"), issued.path(credentials + "SessionToken"), domain);
    }

    private static String presignedToken(String accessKeyId, String domain) {
        return given()
                .urlEncodingEnabled(false)
        .when()
                .post("/v1/authorization-token?domain=" + domain + "&"
                        + EnforcementFixtures.presignedQuery(accessKeyId, "codeartifact"))
        .then()
                .statusCode(200)
                .extract().path("authorizationToken");
    }

    private static void grantReadInDomainPolicy(String domain, String userName) {
        given()
                .header("Authorization", auth(ADMIN, "codeartifact"))
                .contentType("application/json")
                .body("{\"domain\":\"" + domain + "\",\"policyDocument\":" + quoted("""
                        {"Version":"2012-10-17","Statement":[{"Effect":"Allow",
                         "Principal":{"AWS":"arn:aws:iam::%s:user/%s"},
                         "Action":"codeartifact:ReadFromRepository","Resource":"*"}]}
                        """.formatted(ACCOUNT, userName)) + "}")
        .when()
                .put("/v1/domain/permissions/policy")
        .then()
                .statusCode(200);
    }

    private static void iam(String action, String... params) {
        RequestSpecification request = given()
                .contentType("application/x-www-form-urlencoded")
                .header("Authorization", auth(ADMIN, "iam"))
                .formParam("Action", action);
        for (int i = 0; i < params.length; i += 2) {
            request = request.formParam(params[i], params[i + 1]);
        }
        request.when().post("/").then().statusCode(200);
    }

    private ValidatableResponse mavenGet(String token, String domain, String repository) {
        return basic(token).when().get(MAVEN.formatted(domain, repository)).then();
    }

    /** A request carrying the token as Maven, pip and NuGet send it: as the password of the user {@code aws}. */
    private static RequestSpecification basic(String token) {
        return given().header("Authorization", "Basic "
                + Base64.getEncoder().encodeToString(("aws:" + token).getBytes(StandardCharsets.UTF_8)));
    }

    private static String token(String accessKeyId, String domain) {
        return token(accessKeyId, null, domain);
    }

    private static String token(String accessKeyId, String sessionToken, String domain) {
        RequestSpecification request = given().header("Authorization", auth(accessKeyId, "codeartifact"));
        if (sessionToken != null) {
            request = request.header("X-Amz-Security-Token", sessionToken);
        }
        return request
                .queryParam("domain", domain)
        .when()
                .post("/v1/authorization-token")
        .then()
                .statusCode(200)
                .extract().path("authorizationToken");
    }

    private static String repositoryArn(String domain, String repository) {
        return "arn:aws:codeartifact:us-east-1:" + ACCOUNT + ":repository/" + domain + "/" + repository;
    }

    private String domain() {
        String domain = "reads-" + UUID.randomUUID().toString().substring(0, 8);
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
        EnforcementFixtures.putUserPolicy(baseUri.getPort(), auth(ADMIN, "iam"), userName, "Packages",
                "{\"Version\":\"2012-10-17\",\"Statement\":[" + String.join(",", statements) + "]}");
        return user;
    }

    private static String userName() {
        return "reads-user-" + UUID.randomUUID().toString().substring(0, 8);
    }

    private static String quoted(String json) {
        return "\"" + json.strip().replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "") + "\"";
    }
}
