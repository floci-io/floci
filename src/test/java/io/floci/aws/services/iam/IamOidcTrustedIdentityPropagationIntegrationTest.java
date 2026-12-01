package io.floci.aws.services.iam;

import io.floci.aws.core.common.AwsQueryController;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.not;

/**
 * Integration tests for trusted identity propagation on an IAM OIDC provider, through
 * {@link AwsQueryController} and {@link IamQueryHandler}. Ordered because the cases drive one
 * provider through its configuration lifecycle.
 */
@QuarkusTest
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class IamOidcTrustedIdentityPropagationIntegrationTest {

    private static final String IAM_CREDENTIAL =
            "AWS4-HMAC-SHA256 Credential=test/20260227/us-east-1/iam/aws4_request";

    private static final String OIDC_URL = "https://oidc.tip.example.com/id/INTEGRATION";
    private static final String OIDC_HOST = "oidc.tip.example.com/id/INTEGRATION";
    private static final String THUMBPRINT = "9e99a48a9960b14926bb7f3b02e22da2b0ab7280";
    private static final String IDENTITY_CENTER_INSTANCE = "arn:aws:sso:::instance/ssoins-7223b02a5d9f7c8e";

    private static String providerArn;

    @Test
    @Order(1)
    void createWithContextProviderAndIdentityCenterInstance() {
        providerArn = given()
            .formParam("Action", "CreateOpenIDConnectProvider")
            .formParam("Url", OIDC_URL)
            .formParam("ThumbprintList.member.1", THUMBPRINT)
            .formParam("ContextProvider.SubjectSourceKey", "sub")
            .formParam("ContextProvider.SubjectTypeValue", "user")
            .formParam("ContextProvider.KeyDefinitionList.member.1.SourceKey", "department")
            .formParam("ContextProvider.KeyDefinitionList.member.1.TargetKey", "department")
            .formParam("IdentityCenterInstanceArn", IDENTITY_CENTER_INSTANCE)
            .header("Authorization", IAM_CREDENTIAL)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("CreateOpenIDConnectProviderResponse.CreateOpenIDConnectProviderResult"
                    + ".OpenIDConnectProviderArn", containsString(":oidc-provider/" + OIDC_HOST))
            .extract().path("CreateOpenIDConnectProviderResponse.CreateOpenIDConnectProviderResult"
                    + ".OpenIDConnectProviderArn");
    }

    @Test
    @Order(2)
    void getReportsTheContextProviderAndTheResolvedIdentityStore() {
        given()
            .formParam("Action", "GetOpenIDConnectProvider")
            .formParam("OpenIDConnectProviderArn", providerArn)
            .header("Authorization", IAM_CREDENTIAL)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("GetOpenIDConnectProviderResponse.GetOpenIDConnectProviderResult"
                    + ".ContextProvider.SubjectSourceKey", equalTo("sub"))
            .body("GetOpenIDConnectProviderResponse.GetOpenIDConnectProviderResult"
                    + ".ContextProvider.SubjectTypeValue", equalTo("user"))
            .body("GetOpenIDConnectProviderResponse.GetOpenIDConnectProviderResult"
                    + ".ContextProvider.KeyDefinitionList.member.SourceKey", equalTo("department"))
            .body("GetOpenIDConnectProviderResponse.GetOpenIDConnectProviderResult"
                    + ".ContextProvider.KeyDefinitionList.member.TargetKey", equalTo("department"))
            .body("GetOpenIDConnectProviderResponse.GetOpenIDConnectProviderResult"
                    + ".IdentityCenterInstanceArn", equalTo(IDENTITY_CENTER_INSTANCE))
            .body("GetOpenIDConnectProviderResponse.GetOpenIDConnectProviderResult"
                    + ".IdentityStoreArn", containsString(":identitystore::"));
    }

    @Test
    @Order(3)
    void updateReplacesTheContextProvider() {
        given()
            .formParam("Action", "UpdateOpenIDConnectProvider")
            .formParam("OpenIDConnectProviderArn", providerArn)
            .formParam("ContextProvider.SubjectSourceKey", "email")
            .formParam("ContextProvider.SubjectTypeSourceKey", "role")
            .formParam("ContextProvider.KeyDefinitionList.member.1.SourceKey", "group")
            .formParam("ContextProvider.KeyDefinitionList.member.1.TargetKey", "team")
            .header("Authorization", IAM_CREDENTIAL)
        .when()
            .post("/")
        .then()
            .statusCode(200);

        given()
            .formParam("Action", "GetOpenIDConnectProvider")
            .formParam("OpenIDConnectProviderArn", providerArn)
            .header("Authorization", IAM_CREDENTIAL)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("GetOpenIDConnectProviderResponse.GetOpenIDConnectProviderResult"
                    + ".ContextProvider.SubjectSourceKey", equalTo("email"))
            .body("GetOpenIDConnectProviderResponse.GetOpenIDConnectProviderResult"
                    + ".ContextProvider.SubjectTypeSourceKey", equalTo("role"))
            .body(not(containsString("<SubjectTypeValue>")));
    }

    @Test
    @Order(4)
    void removingTheContextBeforeTheInstanceIsRefused() {
        given()
            .formParam("Action", "UpdateOpenIDConnectProvider")
            .formParam("OpenIDConnectProviderArn", providerArn)
            .formParam("RemoveContextProvider", "true")
            .header("Authorization", IAM_CREDENTIAL)
        .when()
            .post("/")
        .then()
            .statusCode(400)
            .body("ErrorResponse.Error.Code", equalTo("InvalidInput"));

        given()
            .formParam("Action", "GetOpenIDConnectProvider")
            .formParam("OpenIDConnectProviderArn", providerArn)
            .header("Authorization", IAM_CREDENTIAL)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("GetOpenIDConnectProviderResponse.GetOpenIDConnectProviderResult"
                    + ".ContextProvider.SubjectSourceKey", equalTo("email"));
    }

    @Test
    @Order(5)
    void removeTheInstanceThenTheContextProvider() {
        given()
            .formParam("Action", "UpdateOpenIDConnectProvider")
            .formParam("OpenIDConnectProviderArn", providerArn)
            .formParam("RemoveIdentityCenterInstance", "true")
            .header("Authorization", IAM_CREDENTIAL)
        .when()
            .post("/")
        .then()
            .statusCode(200);

        given()
            .formParam("Action", "GetOpenIDConnectProvider")
            .formParam("OpenIDConnectProviderArn", providerArn)
            .header("Authorization", IAM_CREDENTIAL)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body(not(containsString("<IdentityCenterInstanceArn>")))
            .body(not(containsString("<IdentityStoreArn>")))
            .body("GetOpenIDConnectProviderResponse.GetOpenIDConnectProviderResult"
                    + ".ContextProvider.SubjectSourceKey", equalTo("email"));

        given()
            .formParam("Action", "UpdateOpenIDConnectProvider")
            .formParam("OpenIDConnectProviderArn", providerArn)
            .formParam("RemoveContextProvider", "true")
            .header("Authorization", IAM_CREDENTIAL)
        .when()
            .post("/")
        .then()
            .statusCode(200);

        given()
            .formParam("Action", "GetOpenIDConnectProvider")
            .formParam("OpenIDConnectProviderArn", providerArn)
            .header("Authorization", IAM_CREDENTIAL)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body(not(containsString("<ContextProvider>")))
            .body(not(containsString("<IdentityCenterInstanceArn>")))
            .body(not(containsString("<IdentityStoreArn>")));
    }

    @Test
    @Order(6)
    void oneRequestCannotChangeBothConfigurations() {
        given()
            .formParam("Action", "UpdateOpenIDConnectProvider")
            .formParam("OpenIDConnectProviderArn", providerArn)
            .formParam("ContextProvider.SubjectSourceKey", "sub")
            .formParam("IdentityCenterInstanceArn", IDENTITY_CENTER_INSTANCE)
            .header("Authorization", IAM_CREDENTIAL)
        .when()
            .post("/")
        .then()
            .statusCode(400)
            .body("ErrorResponse.Error.Code", equalTo("InvalidInput"));
    }

    @Test
    @Order(7)
    void missingProviderArnIsAValidationError() {
        given()
            .formParam("Action", "UpdateOpenIDConnectProvider")
            .formParam("ContextProvider.SubjectSourceKey", "sub")
            .header("Authorization", IAM_CREDENTIAL)
        .when()
            .post("/")
        .then()
            .statusCode(400)
            .body("ErrorResponse.Error.Code", equalTo("ValidationError"));
    }

    @Test
    @Order(8)
    void unknownProviderArnIsRejected() {
        given()
            .formParam("Action", "UpdateOpenIDConnectProvider")
            .formParam("OpenIDConnectProviderArn",
                    "arn:aws:iam::000000000000:oidc-provider/missing.example.com")
            .formParam("ContextProvider.SubjectSourceKey", "sub")
            .header("Authorization", IAM_CREDENTIAL)
        .when()
            .post("/")
        .then()
            .statusCode(404)
            .body("ErrorResponse.Error.Code", equalTo("NoSuchEntity"));
    }

    @Test
    @Order(9)
    void anIdentityCenterInstanceRequiresAContextProviderOnCreate() {
        given()
            .formParam("Action", "CreateOpenIDConnectProvider")
            .formParam("Url", "https://oidc.tip.example.com/id/NO-CONTEXT")
            .formParam("ThumbprintList.member.1", THUMBPRINT)
            .formParam("IdentityCenterInstanceArn", IDENTITY_CENTER_INSTANCE)
            .header("Authorization", IAM_CREDENTIAL)
        .when()
            .post("/")
        .then()
            .statusCode(400)
            .body("ErrorResponse.Error.Code", equalTo("InvalidInput"));
    }

    @Test
    @Order(10)
    void deleteTheProvider() {
        given()
            .formParam("Action", "DeleteOpenIDConnectProvider")
            .formParam("OpenIDConnectProviderArn", providerArn)
            .header("Authorization", IAM_CREDENTIAL)
        .when()
            .post("/")
        .then()
            .statusCode(200);
    }
}
