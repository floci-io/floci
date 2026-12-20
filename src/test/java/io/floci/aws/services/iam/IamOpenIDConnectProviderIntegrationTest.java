package io.floci.aws.services.iam;

import io.floci.aws.core.common.AwsQueryController;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.specification.RequestSpecification;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.*;

/**
 * Integration tests for IAM OIDC identity providers via the Query Protocol, covering the full
 * HTTP stack through {@link AwsQueryController} → {@link IamQueryHandler}.
 *
 * <p>Ordered because the cases drive one provider through its lifecycle.
 */
@QuarkusTest
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class IamOpenIDConnectProviderIntegrationTest {

    private static final String IAM_CREDENTIAL =
            "AWS4-HMAC-SHA256 Credential=test/20260227/us-east-1/iam/aws4_request";

    private static final String OIDC_URL =
            "https://oidc.eks.eu-central-1.amazonaws.com/id/INTEGRATION0EXAMPLE";
    private static final String OIDC_HOST =
            "oidc.eks.eu-central-1.amazonaws.com/id/INTEGRATION0EXAMPLE";
    private static final String THUMBPRINT = "9e99a48a9960b14926bb7f3b02e22da2b0ab7280";

    private static String providerArn;

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @Test
    @Order(1)
    void createOpenIDConnectProvider() {
        providerArn = given()
            .formParam("Action", "CreateOpenIDConnectProvider")
            .formParam("Url", OIDC_URL)
            .formParam("ClientIDList.member.1", "sts.amazonaws.com")
            .formParam("ThumbprintList.member.1", THUMBPRINT)
            .formParam("Tags.member.1.Key", "env")
            .formParam("Tags.member.1.Value", "test")
            .header("Authorization", IAM_CREDENTIAL)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .contentType("application/xml")
            .body("CreateOpenIDConnectProviderResponse.CreateOpenIDConnectProviderResult"
                    + ".OpenIDConnectProviderArn", containsString(":oidc-provider/" + OIDC_HOST))
            .extract().path("CreateOpenIDConnectProviderResponse.CreateOpenIDConnectProviderResult"
                    + ".OpenIDConnectProviderArn");
    }

    @Test
    @Order(2)
    void getReturnsTheUrlWithoutItsScheme() {
        given()
            .formParam("Action", "GetOpenIDConnectProvider")
            .formParam("OpenIDConnectProviderArn", providerArn)
            .header("Authorization", IAM_CREDENTIAL)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("GetOpenIDConnectProviderResponse.GetOpenIDConnectProviderResult.Url", equalTo(OIDC_HOST))
            .body("GetOpenIDConnectProviderResponse.GetOpenIDConnectProviderResult.ClientIDList.member",
                    equalTo("sts.amazonaws.com"))
            .body("GetOpenIDConnectProviderResponse.GetOpenIDConnectProviderResult.ThumbprintList.member",
                    equalTo(THUMBPRINT))
            .body("GetOpenIDConnectProviderResponse.GetOpenIDConnectProviderResult.CreateDate",
                    not(emptyOrNullString()));
    }

    @Test
    @Order(3)
    void listReturnsTheCreatedProvider() {
        given()
            .formParam("Action", "ListOpenIDConnectProviders")
            .header("Authorization", IAM_CREDENTIAL)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("ListOpenIDConnectProvidersResponse.ListOpenIDConnectProvidersResult"
                    + ".OpenIDConnectProviderList.member.Arn", equalTo(providerArn));
    }

    @Test
    @Order(4)
    void creatingTheSameUrlTwiceIsRejected() {
        given()
            .formParam("Action", "CreateOpenIDConnectProvider")
            .formParam("Url", OIDC_URL)
            .formParam("ThumbprintList.member.1", THUMBPRINT)
            .header("Authorization", IAM_CREDENTIAL)
        .when()
            .post("/")
        .then()
            .statusCode(409)
            .body("ErrorResponse.Error.Code", equalTo("EntityAlreadyExists"));
    }

    @Test
    @Order(5)
    void addAndRemoveClientId() {
        given()
            .formParam("Action", "AddClientIDToOpenIDConnectProvider")
            .formParam("OpenIDConnectProviderArn", providerArn)
            .formParam("ClientID", "extra.audience")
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
            .body("GetOpenIDConnectProviderResponse.GetOpenIDConnectProviderResult.ClientIDList.member",
                    hasItems("sts.amazonaws.com", "extra.audience"));

        given()
            .formParam("Action", "RemoveClientIDFromOpenIDConnectProvider")
            .formParam("OpenIDConnectProviderArn", providerArn)
            .formParam("ClientID", "extra.audience")
            .header("Authorization", IAM_CREDENTIAL)
        .when()
            .post("/")
        .then()
            .statusCode(200);
    }

    @Test
    @Order(6)
    void updateThumbprint() {
        given()
            .formParam("Action", "UpdateOpenIDConnectProviderThumbprint")
            .formParam("OpenIDConnectProviderArn", providerArn)
            .formParam("ThumbprintList.member.1", "1111111111111111111111111111111111111111")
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
            .body("GetOpenIDConnectProviderResponse.GetOpenIDConnectProviderResult.ThumbprintList.member",
                    equalTo("1111111111111111111111111111111111111111"));
    }

    @Test
    @Order(7)
    void listTags() {
        given()
            .formParam("Action", "ListOpenIDConnectProviderTags")
            .formParam("OpenIDConnectProviderArn", providerArn)
            .header("Authorization", IAM_CREDENTIAL)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("ListOpenIDConnectProviderTagsResponse.ListOpenIDConnectProviderTagsResult"
                    + ".Tags.member.Key", equalTo("env"));
    }

    @Test
    @Order(8)
    void getUnknownArnIsRejected() {
        given()
            .formParam("Action", "GetOpenIDConnectProvider")
            .formParam("OpenIDConnectProviderArn",
                    "arn:aws:iam::000000000000:oidc-provider/nope.example.com/id/X")
            .header("Authorization", IAM_CREDENTIAL)
        .when()
            .post("/")
        .then()
            .statusCode(404)
            .body("ErrorResponse.Error.Code", equalTo("NoSuchEntity"));
    }

    @Test
    @Order(9)
    void nonHttpsUrlIsRejected() {
        given()
            .formParam("Action", "CreateOpenIDConnectProvider")
            .formParam("Url", "http://oidc.example.com/id/insecure")
            .formParam("ThumbprintList.member.1", THUMBPRINT)
            .header("Authorization", IAM_CREDENTIAL)
        .when()
            .post("/")
        .then()
            .statusCode(400)
            .body("ErrorResponse.Error.Code", equalTo("ValidationError"));
    }

    /**
     * IdentityCenterInstanceArn names an IAM Identity Center instance; the ARN of a provider there is refused, and no
     * provider is made for the request's Url.
     */
    @Test
    @Order(9)
    void anIdentityCenterInstanceArnNamingAnythingElseIsRejected() {
        given()
            .formParam("Action", "CreateOpenIDConnectProvider")
            .formParam("Url", "https://oidc.example.com/id/spoofed")
            .formParam("IdentityCenterInstanceArn", providerArn)
            .header("Authorization", IAM_CREDENTIAL)
        .when()
            .post("/")
        .then()
            .statusCode(400)
            .body("ErrorResponse.Error.Code", equalTo("InvalidInput"));
        given()
            .formParam("Action", "GetOpenIDConnectProvider")
            .formParam("OpenIDConnectProviderArn", providerArn.replace(OIDC_HOST, "oidc.example.com/id/spoofed"))
            .header("Authorization", IAM_CREDENTIAL)
        .when()
            .post("/")
        .then()
            .statusCode(404);
    }

    @Test
    @Order(10)
    void deleteOpenIDConnectProvider() {
        given()
            .formParam("Action", "DeleteOpenIDConnectProvider")
            .formParam("OpenIDConnectProviderArn", providerArn)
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
            .statusCode(404)
            .body("ErrorResponse.Error.Code", equalTo("NoSuchEntity"));
    }

    @Test
    @Order(11)
    void createGetAndUpdateTrustedIdentityPropagation() {
        String instanceArn = given()
            .contentType("application/x-amz-json-1.1")
            .header("Authorization", "AWS4-HMAC-SHA256 Credential=test/20260227/us-east-1/sso/aws4_request")
            .header("X-Amz-Target", "SWBExternalService.ListInstances")
            .body("{}")
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .extract().path("Instances[0].InstanceArn");

        String arn = given()
            .formParam("Action", "CreateOpenIDConnectProvider")
            .formParam("Url", "https://tip.example.com/id/1")
            .formParam("ClientIDList.member.1", "sts.amazonaws.com")
            .formParam("ThumbprintList.member.1", THUMBPRINT)
            .formParam("ContextProvider.SubjectSourceKey", "sub")
            .formParam("ContextProvider.SubjectTypeValue", "user<a&b>")
            .formParam("ContextProvider.KeyDefinitionList.member.1.SourceKey", "dept")
            .formParam("ContextProvider.KeyDefinitionList.member.1.TargetKey", "department")
            .formParam("IdentityCenterInstanceArn", instanceArn)
            .header("Authorization", IAM_CREDENTIAL)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .extract().path("CreateOpenIDConnectProviderResponse.CreateOpenIDConnectProviderResult"
                    + ".OpenIDConnectProviderArn");

        try {
            given()
                .formParam("Action", "GetOpenIDConnectProvider")
                .formParam("OpenIDConnectProviderArn", arn)
                .header("Authorization", IAM_CREDENTIAL)
            .when()
                .post("/")
            .then()
                .statusCode(200)
                .body("GetOpenIDConnectProviderResponse.GetOpenIDConnectProviderResult"
                        + ".ContextProvider.SubjectSourceKey", equalTo("sub"))
                .body("GetOpenIDConnectProviderResponse.GetOpenIDConnectProviderResult"
                        + ".ContextProvider.SubjectTypeValue", equalTo("user<a&b>"))
                .body("GetOpenIDConnectProviderResponse.GetOpenIDConnectProviderResult"
                        + ".ContextProvider.KeyDefinitionList.member.SourceKey", equalTo("dept"))
                .body("GetOpenIDConnectProviderResponse.GetOpenIDConnectProviderResult"
                        + ".ContextProvider.KeyDefinitionList.member.TargetKey", equalTo("department"))
                .body("GetOpenIDConnectProviderResponse.GetOpenIDConnectProviderResult"
                        + ".IdentityCenterInstanceArn", equalTo(instanceArn))
                .body("GetOpenIDConnectProviderResponse.GetOpenIDConnectProviderResult"
                        + ".IdentityStoreArn", startsWith("arn:aws:identitystore::000000000000:identitystore/d-"));

            // Non-boolean Remove flag is refused with ValidationError rather than treated as false.
            given()
                .formParam("Action", "UpdateOpenIDConnectProvider")
                .formParam("OpenIDConnectProviderArn", arn)
                .formParam("RemoveContextProvider", "tru")
                .header("Authorization", IAM_CREDENTIAL)
            .when()
                .post("/")
            .then()
                .statusCode(400)
                .body("ErrorResponse.Error.Code", equalTo("ValidationError"));

            // More than 10 KeyDefinitionList entries are rejected by the vendored request shape.
            RequestSpecification tooManyKeys = given()
                .formParam("Action", "UpdateOpenIDConnectProvider")
                .formParam("OpenIDConnectProviderArn", arn)
                .formParam("ContextProvider.SubjectSourceKey", "sub")
                .header("Authorization", IAM_CREDENTIAL);
            for (int i = 1; i <= 11; i++) {
                tooManyKeys.formParam("ContextProvider.KeyDefinitionList.member." + i + ".SourceKey", "k" + i);
            }
            tooManyKeys.when().post("/")
            .then()
                .statusCode(400)
                .body("ErrorResponse.Error.Code", equalTo("ValidationError"));

            // Removing ContextProvider while an instance is still associated is refused.
            given()
                .formParam("Action", "UpdateOpenIDConnectProvider")
                .formParam("OpenIDConnectProviderArn", arn)
                .formParam("RemoveContextProvider", "true")
                .header("Authorization", IAM_CREDENTIAL)
            .when()
                .post("/")
            .then()
                .statusCode(400)
                .body("ErrorResponse.Error.Code", equalTo("InvalidInput"));

            // Disassociate the instance, then replace ContextProvider, then remove ContextProvider.
            given()
                .formParam("Action", "UpdateOpenIDConnectProvider")
                .formParam("OpenIDConnectProviderArn", arn)
                .formParam("RemoveIdentityCenterInstance", "true")
                .header("Authorization", IAM_CREDENTIAL)
            .when()
                .post("/")
            .then()
                .statusCode(200);

            given()
                .formParam("Action", "UpdateOpenIDConnectProvider")
                .formParam("OpenIDConnectProviderArn", arn)
                .formParam("ContextProvider.SubjectSourceKey", "email")
                .formParam("ContextProvider.SubjectTypeSourceKey", "subject_kind")
                .header("Authorization", IAM_CREDENTIAL)
            .when()
                .post("/")
            .then()
                .statusCode(200);

            given()
                .formParam("Action", "GetOpenIDConnectProvider")
                .formParam("OpenIDConnectProviderArn", arn)
                .header("Authorization", IAM_CREDENTIAL)
            .when()
                .post("/")
            .then()
                .statusCode(200)
                .body("GetOpenIDConnectProviderResponse.GetOpenIDConnectProviderResult"
                        + ".ContextProvider.SubjectSourceKey", equalTo("email"))
                .body("GetOpenIDConnectProviderResponse.GetOpenIDConnectProviderResult"
                        + ".ContextProvider.SubjectTypeSourceKey", equalTo("subject_kind"))
                .body(not(containsString("<IdentityCenterInstanceArn>")))
                .body(not(containsString("<IdentityStoreArn>")));

            given()
                .formParam("Action", "UpdateOpenIDConnectProvider")
                .formParam("OpenIDConnectProviderArn", arn)
                .formParam("RemoveContextProvider", "true")
                .header("Authorization", IAM_CREDENTIAL)
            .when()
                .post("/")
            .then()
                .statusCode(200);

            given()
                .formParam("Action", "GetOpenIDConnectProvider")
                .formParam("OpenIDConnectProviderArn", arn)
                .header("Authorization", IAM_CREDENTIAL)
            .when()
                .post("/")
            .then()
                .statusCode(200)
                .body(not(containsString("<ContextProvider>")));
        } finally {
            given()
                .formParam("Action", "DeleteOpenIDConnectProvider")
                .formParam("OpenIDConnectProviderArn", arn)
                .header("Authorization", IAM_CREDENTIAL)
            .when()
                .post("/");
        }
    }

    @Test
    @Order(12)
    void getResolvesIdentityStoreArnInNonDefaultAccount() {
        String account = "444455556666";
        String ssoAuth = "AWS4-HMAC-SHA256 Credential=" + account + "/20260227/us-east-1/sso/aws4_request";
        String iamAuth = "AWS4-HMAC-SHA256 Credential=" + account + "/20260227/us-east-1/iam/aws4_request";

        String instanceArn = given()
            .contentType("application/x-amz-json-1.1")
            .header("Authorization", ssoAuth)
            .header("X-Amz-Target", "SWBExternalService.CreateInstance")
            .body("{\"Name\":\"oidc-tip-test\"}")
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .extract().path("InstanceArn");

        String identityStoreId = given()
            .contentType("application/x-amz-json-1.1")
            .header("Authorization", ssoAuth)
            .header("X-Amz-Target", "SWBExternalService.ListInstances")
            .body("{}")
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .extract().path("Instances[0].IdentityStoreId");

        String arn = given()
            .formParam("Action", "CreateOpenIDConnectProvider")
            .formParam("Url", "https://tip-other-account.example.com/id/1")
            .formParam("ThumbprintList.member.1", THUMBPRINT)
            .formParam("ContextProvider.SubjectSourceKey", "sub")
            .formParam("IdentityCenterInstanceArn", instanceArn)
            .header("Authorization", iamAuth)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .extract().path("CreateOpenIDConnectProviderResponse.CreateOpenIDConnectProviderResult"
                    + ".OpenIDConnectProviderArn");

        try {
            given()
                .formParam("Action", "GetOpenIDConnectProvider")
                .formParam("OpenIDConnectProviderArn", arn)
                .header("Authorization", iamAuth)
            .when()
                .post("/")
            .then()
                .statusCode(200)
                .body("GetOpenIDConnectProviderResponse.GetOpenIDConnectProviderResult"
                        + ".IdentityCenterInstanceArn", equalTo(instanceArn))
                .body("GetOpenIDConnectProviderResponse.GetOpenIDConnectProviderResult"
                        + ".IdentityStoreArn",
                        equalTo("arn:aws:identitystore::" + account + ":identitystore/" + identityStoreId));
        } finally {
            given()
                .formParam("Action", "DeleteOpenIDConnectProvider")
                .formParam("OpenIDConnectProviderArn", arn)
                .header("Authorization", iamAuth)
            .when()
                .post("/");
            given()
                .contentType("application/x-amz-json-1.1")
                .header("Authorization", ssoAuth)
                .header("X-Amz-Target", "SWBExternalService.DeleteInstance")
                .body("{\"InstanceArn\":\"" + instanceArn + "\"}")
            .when()
                .post("/");
        }
    }
}
