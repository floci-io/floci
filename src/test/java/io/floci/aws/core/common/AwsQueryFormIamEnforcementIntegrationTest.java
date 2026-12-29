package io.floci.aws.core.common;

import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.floci.aws.testutil.AwsRequestSigner;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.UUID;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.floci.aws.testing.EnforcementFixtures.policyOf;
import static io.floci.aws.testing.EnforcementFixtures.statement;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.greaterThanOrEqualTo;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The form of a Query request is authorized as the operation that serves it reads it. */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class AwsQueryFormIamEnforcementIntegrationTest {

    private static final String FORM = "application/x-www-form-urlencoded";
    private static final String ADMIN = auth("000000000000", "iam");

    @TestHTTPResource("/")
    static URI baseUri;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    private final String suffix = UUID.randomUUID().toString().substring(0, 8);
    private final String created = "form-created-" + suffix;

    @BeforeEach
    void removeWhatShouldNotBeCreated() {
        cleanup.register(() -> admin("DeleteUser", "UserName=" + created));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "Action=ListUsers&%41ction=CreateUser",
            "%41ction=ListUsers&Action=CreateUser",
            "Action=ListUsers&Actio%6E=CreateUser",
            "Actio%6E=ListUsers&Action=CreateUser",
            "Action=ListUsers&Action=CreateUser",
            "Action=ListUsers&Operation=CreateUser",
            "%4Fperation=ListUsers&Operation=CreateUser"})
    void theActionThatIsAuthorizedIsServed(String actions) {
        AwsRequestSigner caller = caller(statement("Allow", "iam:ListUsers", "*"));

        send(caller, actions + "&Version=2010-05-08&UserName=" + created)
                .statusCode(200).body(containsString("<ListUsersResponse"));

        admin("GetUser", "UserName=" + created).statusCode(404);
        send(caller, "Action=CreateUser&Version=2010-05-08&UserName=" + created).statusCode(403);
    }

    @Test
    void anActionIsReadWhole() {
        AwsRequestSigner caller = caller(statement("Allow", "iam:*", "*"), statement("Deny", "iam:CreateUser", "*"));

        send(caller, "Action=CreateUser=&Version=2010-05-08&UserName=" + created)
                .statusCode(greaterThanOrEqualTo(400));
        send(caller, "Action=CreateUser=1&Version=2010-05-08&UserName=" + created)
                .statusCode(greaterThanOrEqualTo(400));

        admin("GetUser", "UserName=" + created).statusCode(404);
    }

    @ParameterizedTest
    @ValueSource(strings = {"UserName=%1$s=1", "UserName=%1$s%%3D1", "UserName=%1$s=1&User%%4Eame=%1$s",
            "User%%4Eame=%1$s=1&UserName=%1$s"})
    void theResourceThatIsAuthorizedIsActedOn(String name) {
        String kept = "form-kept-" + suffix;
        for (String user : new String[] {kept, kept + "%3D1"}) {
            admin("CreateUser", "UserName=" + user).statusCode(200);
            cleanup.register(() -> admin("DeleteUser", "UserName=" + user));
        }
        AwsRequestSigner caller = caller(statement("Allow", "iam:DeleteUser", "*"),
                statement("Deny", "iam:DeleteUser", "arn:aws:iam::*:user/" + kept));

        send(caller, "Action=DeleteUser&Version=2010-05-08&UserName=" + kept).statusCode(403);
        send(caller, "Action=DeleteUser&Version=2010-05-08&" + name.formatted(kept)).statusCode(200);

        admin("GetUser", "UserName=" + kept).statusCode(200);
        admin("GetUser", "UserName=" + kept + "%3D1").statusCode(404);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "Action=AssumeRoleWithWebIdentity&%41ction=CreateUser",
            "%41ction=AssumeRoleWithWebIdentity&Action=CreateUser",
            "Action=AssumeRoleWithWebIdentity&Actio%6E=CreateUser",
            "Actio%6E=AssumeRoleWithWebIdentity&Action=CreateUser",
            "Action=AssumeRoleWithSAML&%41ction=CreateUser",
            "%41ction=AssumeRoleWithSAML&Action=CreateUser"})
    void anUnsignedRequestIsServedAsTheOperationThatNeedsNoSignature(String actions) {
        given().contentType(FORM).body(actions + "&UserName=" + created).post("/")
                .then().statusCode(greaterThanOrEqualTo(400));

        admin("GetUser", "UserName=" + created).statusCode(404);
    }

    @ParameterizedTest
    @ValueSource(strings = {"application/*", "*/*"})
    void aBodyThatNamesNoFormIsServedAsNone(String contentType) throws Exception {
        try (HttpClient client = HttpClient.newHttpClient()) {
            HttpResponse<String> answer = client.send(HttpRequest.newBuilder(baseUri)
                    .header("Content-Type", contentType)
                    .POST(HttpRequest.BodyPublishers.ofString("Action=CreateUser&UserName=" + created)).build(),
                    HttpResponse.BodyHandlers.ofString());
            assertTrue(answer.statusCode() >= 400, answer.statusCode() + " " + answer.body());
        }

        admin("GetUser", "UserName=" + created).statusCode(404);
    }

    private AwsRequestSigner caller(String... statements) {
        String user = "form-caller-" + suffix;
        EnforcementFixtures.UserCredentials keys =
                EnforcementFixtures.createUser(cleanup, baseUri.getPort(), ADMIN, user);
        EnforcementFixtures.putUserPolicy(baseUri.getPort(), ADMIN, user, "form", policyOf(String.join(",", statements)));
        return AwsRequestSigner.signedAs(keys.accessKeyId(), keys.secretAccessKey(), "iam");
    }

    private static ValidatableResponse send(AwsRequestSigner caller, String form) {
        return given().filter(caller).contentType(FORM).body(form).post("/").then();
    }

    private static ValidatableResponse admin(String action, String form) {
        return given().header("Authorization", ADMIN).contentType(FORM)
                .body("Action=" + action + "&Version=2010-05-08&" + form).post("/").then();
    }
}
