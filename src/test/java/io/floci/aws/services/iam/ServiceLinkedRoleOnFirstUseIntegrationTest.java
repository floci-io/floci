package io.floci.aws.services.iam;

import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.ExtractableResponse;
import io.restassured.response.Response;
import io.restassured.specification.RequestSpecification;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Services that create their own service-linked role do so in IAM, so the role a resource reports
 * is one GetRole answers for. Each test has an account of its own, so a role another class made
 * cannot pass for one this use made.
 */
@QuarkusTest
class ServiceLinkedRoleOnFirstUseIntegrationTest {

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @Test
    void enablingGuardDutyCreatesTheRoleItsDetectorReports() {
        String account = "381492760101";
        String detectorId = given()
                .contentType("application/json")
                .header("Authorization", auth(account, "guardduty"))
                .body("{\"enable\":false}")
            .when()
                .post("/detector")
            .then()
                .statusCode(200)
                .extract().path("detectorId");
        assertNoRole(account, "AWSServiceRoleForAmazonGuardDuty");

        given()
                .contentType("application/json")
                .header("Authorization", auth(account, "guardduty"))
                .body("{\"enable\":true}")
            .when()
                .post("/detector/" + detectorId)
            .then()
                .statusCode(200);
        String reported = given()
                .header("Authorization", auth(account, "guardduty"))
            .when()
                .get("/detector/" + detectorId)
            .then()
                .statusCode(200)
                .extract().path("serviceRole");

        assertServiceLinkedRole(account, "AWSServiceRoleForAmazonGuardDuty", "guardduty.amazonaws.com", reported);
    }

    @Test
    void enablingMacieCreatesTheRoleItReports() {
        String account = "381492760102";
        assertNoRole(account, "AWSServiceRoleForAmazonMacie");
        given()
                .contentType("application/json")
                .header("Authorization", auth(account, "macie2"))
                .body("{}")
            .when()
                .post("/macie")
            .then()
                .statusCode(200);
        String reported = given()
                .header("Authorization", auth(account, "macie2"))
            .when()
                .get("/macie")
            .then()
                .statusCode(200)
                .extract().path("serviceRole");

        assertServiceLinkedRole(account, "AWSServiceRoleForAmazonMacie", "macie.amazonaws.com", reported);
    }

    @Test
    void designatingAMacieAdministratorCreatesTheRoleInItsAccount() {
        String management = "381492760105";
        String administrator = "381492760106";
        given()
                .contentType("application/json")
                .header("Authorization", auth(management, "macie2"))
                .body("{\"adminAccountId\":\"" + administrator + "\"}")
            .when()
                .post("/admin")
            .then()
                .statusCode(200);
        String reported = given()
                .header("Authorization", auth(administrator, "macie2"))
            .when()
                .get("/macie")
            .then()
                .statusCode(200)
                .extract().path("serviceRole");

        assertServiceLinkedRole(administrator, "AWSServiceRoleForAmazonMacie", "macie.amazonaws.com", reported);
        assertNoRole(management, "AWSServiceRoleForAmazonMacie");
    }

    @Test
    void registeringAScalableTargetCreatesTheRoleItReports() {
        String account = "381492760103";
        String role = "AWSServiceRoleForApplicationAutoScaling_DynamoDBTable";
        assertNoRole(account, role);
        String target = """
                {"ServiceNamespace": "dynamodb", "ResourceId": "table/first-use",
                 "ScalableDimension": "dynamodb:table:ReadCapacityUnits"%s}
                """;
        autoScaling(account, "RegisterScalableTarget", target.formatted(", \"MinCapacity\": 1, \"MaxCapacity\": 5"));
        try {
            String reported = autoScaling(account, "DescribeScalableTargets",
                    "{\"ServiceNamespace\": \"dynamodb\", \"ResourceIds\": [\"table/first-use\"]}")
                    .path("ScalableTargets[0].RoleARN");

            assertServiceLinkedRole(account, role, "dynamodb.application-autoscaling.amazonaws.com", reported);

            // An update makes it again once the account has deleted it, as AWS does "if the role
            // does not exist already".
            iam(account, "DeleteServiceLinkedRole").formParam("RoleName", role)
                .when().post("/").then().statusCode(200);
            autoScaling(account, "RegisterScalableTarget", target.formatted(", \"MaxCapacity\": 6"));
            assertServiceLinkedRole(account, role, "dynamodb.application-autoscaling.amazonaws.com", reported);
        } finally {
            autoScaling(account, "DeregisterScalableTarget", target.formatted(""));
        }
    }

    @Test
    void aConnectInstanceHasARoleOfItsOwnUntilItIsDeleted() {
        String account = "381492760104";
        String instanceId = given()
                .contentType("application/json")
                .header("Authorization", auth(account, "connect"))
                .body("""
                    {"IdentityManagementType": "CONNECT_MANAGED", "InstanceAlias": "first-use-381492760104",
                     "InboundCallsEnabled": true, "OutboundCallsEnabled": false}
                    """)
            .when()
                .put("/instance")
            .then()
                .statusCode(200)
                .extract().path("Id");
        String role = "AWSServiceRoleForAmazonConnect_" + instanceId.replace("-", "");
        boolean deleted = false;
        try {
            String reported = given()
                    .header("Authorization", auth(account, "connect"))
                .when()
                    .get("/instance/" + instanceId)
                .then()
                    .statusCode(200)
                    .extract().path("Instance.ServiceRole");
            assertServiceLinkedRole(account, role, "connect.amazonaws.com", reported);

            deleteInstance(account, instanceId);
            deleted = true;
            assertNoRole(account, role);
        } finally {
            if (!deleted) {
                deleteInstance(account, instanceId);
            }
        }
    }

    private static void deleteInstance(String account, String instanceId) {
        given()
                .header("Authorization", auth(account, "connect"))
            .when()
                .delete("/instance/" + instanceId)
            .then()
                .statusCode(200);
    }

    private static void assertServiceLinkedRole(String account, String roleName, String principal, String reported) {
        String arn = "arn:aws:iam::" + account + ":role/aws-service-role/" + principal + "/" + roleName;
        iam(account, "GetRole").formParam("RoleName", roleName)
            .when()
                .post("/")
            .then()
                .statusCode(200)
                .body("GetRoleResponse.GetRoleResult.Role.Arn", equalTo(arn))
                .body("GetRoleResponse.GetRoleResult.Role.Path", equalTo("/aws-service-role/" + principal + "/"));
        assertEquals(arn, reported);
    }

    private static void assertNoRole(String account, String roleName) {
        iam(account, "GetRole").formParam("RoleName", roleName)
            .when()
                .post("/")
            .then()
                .statusCode(404);
    }

    private static RequestSpecification iam(String account, String action) {
        return given()
                .header("Authorization", auth(account, "iam"))
                .formParam("Action", action)
                .formParam("Version", "2010-05-08");
    }

    private static ExtractableResponse<Response> autoScaling(String account, String action, String body) {
        return given()
                .contentType("application/x-amz-json-1.1")
                .header("Authorization", auth(account, "application-autoscaling"))
                .header("X-Amz-Target", "AnyScaleFrontendService." + action)
                .body(body)
            .when()
                .post("/")
            .then()
                .statusCode(200)
                .extract();
    }

    private static String auth(String account, String service) {
        return "AWS4-HMAC-SHA256 Credential=" + account + "/20260101/us-east-1/" + service
                + "/aws4_request, SignedHeaders=host, Signature=abc";
    }
}
