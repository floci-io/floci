package io.floci.aws.services.inspector2;

import io.floci.aws.services.organizations.OrganizationsService;
import io.floci.aws.services.organizations.model.Handshake;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasSize;

@QuarkusTest
class Inspector2IntegrationTest {

    @Inject
    OrganizationsService organizationsService;

    @Test
    void delegatedAdminEnablementAndOrganizationConfiguration() {
        String management = "940000000001";
        String administrator = "940000000002";
        createOrganization(management, administrator);

        given().contentType("application/json").header("Authorization", auth(management)).body("{}")
                .post("/delegatedadminaccounts/list").then().statusCode(200);
        given().contentType("application/json").header("Authorization", auth(management))
                .body("{\"delegatedAdminAccountId\":\"" + administrator + "\"}")
                .post("/delegatedadminaccounts/enable").then().statusCode(200)
                .body("delegatedAdminAccountId", equalTo(administrator));
        given().contentType("application/json").header("Authorization", auth(administrator))
                .body("{\"autoEnable\":{\"ec2\":true,\"ecr\":true,\"lambda\":true,"
                        + "\"lambdaCode\":true,\"codeRepository\":true}}")
                .post("/organizationconfiguration/update").then().statusCode(200)
                .body("autoEnable.codeRepository", equalTo(true));
        given().contentType("application/json").header("Authorization", auth(administrator)).body("{}")
                .post("/organizationconfiguration/describe").then().statusCode(200)
                .body("autoEnable.ec2", equalTo(true))
                .body("autoEnable.ecr", equalTo(true))
                .body("autoEnable.lambda", equalTo(true))
                .body("autoEnable.lambdaCode", equalTo(true))
                .body("autoEnable.codeRepository", equalTo(true));
    }

    @Test
    void listDelegatedAdminAccountsPreservesPageSizeValidation() {
        String management = "940000000091";
        createOrganization(management, "940000000092");

        for (String maxResults : new String[] {"null", "0", "6", "2147483648"}) {
            given().contentType("application/json").header("Authorization", auth(management))
                    .body("{\"maxResults\":" + maxResults + "}")
                    .post("/delegatedadminaccounts/list").then().statusCode(400)
                    .body("__type", equalTo("ValidationException"));
        }
        given().contentType("application/json").header("Authorization", auth(management))
                .body("{\"maxResults\":5}")
                .post("/delegatedadminaccounts/list").then().statusCode(200);
    }

    @Test
    void managementAuthorizationAndMembershipAreEnforced() {
        String management = "940000000011";
        String administrator = "940000000012";
        String member = "940000000013";
        String outsider = "950000000014";
        createOrganization(management, administrator, member);

        given().contentType("application/json").header("Authorization", auth(member))
                .body("{\"delegatedAdminAccountId\":\"" + administrator + "\"}")
                .post("/delegatedadminaccounts/enable").then().statusCode(403)
                .body("__type", equalTo("AccessDeniedException"));
        given().contentType("application/json").header("Authorization", auth(management))
                .body("{\"delegatedAdminAccountId\":\"" + outsider + "\"}")
                .post("/delegatedadminaccounts/enable").then().statusCode(404)
                .body("__type", equalTo("ResourceNotFoundException"));
    }

    @Test
    void delegatedAdminManagesMemberPerResourceState() {
        String management = "940000000021";
        String administrator = "940000000022";
        String member = "940000000023";
        createOrganization(management, administrator, member);
        designateAdministrator(management, administrator);

        given().contentType("application/json").header("Authorization", auth(administrator))
                .body("{\"accountIds\":[\"" + member + "\"],\"resourceTypes\":[\"EC2\"]}")
                .post("/enable").then().statusCode(200)
                .body("accounts[0].accountId", equalTo(member))
                .body("accounts[0].resourceStatus.ec2", equalTo("ENABLING"))
                .body("accounts[0].resourceStatus.ecr", equalTo("DISABLED"));

        String body = "{\"accountIds\":[\"" + member + "\"]}";
        given().contentType("application/json").header("Authorization", auth(administrator)).body(body)
                .post("/status/batch/get").then().statusCode(200)
                .body("accounts", hasSize(1))
                .body("accounts[0].accountId", equalTo(member))
                .body("accounts[0].state.status", equalTo("ENABLING"))
                .body("accounts[0].resourceState.ec2.status", equalTo("ENABLING"))
                .body("accounts[0].resourceState.ecr.status", equalTo("DISABLED"));
        given().contentType("application/json").header("Authorization", auth(administrator)).body(body)
                .post("/status/batch/get").then().statusCode(200)
                .body("accounts[0].state.status", equalTo("ENABLED"))
                .body("accounts[0].resourceState.ec2.status", equalTo("ENABLED"))
                .body("accounts[0].resourceState.ecr.status", equalTo("DISABLED"));
    }

    @Test
    void memberCanEnableItselfWithOmittedAccountIds() {
        String management = "940000000031";
        String member = "940000000032";
        createOrganization(management, member);

        given().contentType("application/json").header("Authorization", auth(member))
                .body("{\"resourceTypes\":[\"ECR\"]}")
                .post("/enable").then().statusCode(200)
                .body("accounts[0].accountId", equalTo(member))
                .body("accounts[0].resourceStatus.ecr", equalTo("ENABLING"));
        given().contentType("application/json").header("Authorization", auth(member)).body("{}")
                .post("/status/batch/get").then().statusCode(200)
                .body("accounts", hasSize(1))
                .body("accounts[0].accountId", equalTo(member));
    }

    @Test
    void disableSelectedScanTypePreservesOthers() {
        String management = "940000000071";
        String member = "940000000072";
        createOrganization(management, member);

        given().contentType("application/json").header("Authorization", auth(member))
                .body("{\"resourceTypes\":[\"EC2\",\"ECR\"]}")
                .post("/enable").then().statusCode(200);
        given().contentType("application/json").header("Authorization", auth(member)).body("{}")
                .post("/status/batch/get").then().statusCode(200);
        given().contentType("application/json").header("Authorization", auth(member)).body("{}")
                .post("/status/batch/get").then().statusCode(200);

        given().contentType("application/json").header("Authorization", auth(member))
                .body("{\"resourceTypes\":[\"EC2\"]}")
                .post("/disable").then().statusCode(200)
                .body("accounts[0].status", equalTo("DISABLING"))
                .body("accounts[0].resourceStatus.ec2", equalTo("DISABLING"))
                .body("accounts[0].resourceStatus.ecr", equalTo("ENABLED"));

        given().contentType("application/json").header("Authorization", auth(member)).body("{}")
                .post("/status/batch/get").then().statusCode(200)
                .body("accounts[0].state.status", equalTo("DISABLING"));
        given().contentType("application/json").header("Authorization", auth(member)).body("{}")
                .post("/status/batch/get").then().statusCode(200)
                .body("accounts[0].state.status", equalTo("ENABLED"))
                .body("accounts[0].resourceState.ec2.status", equalTo("DISABLED"))
                .body("accounts[0].resourceState.ecr.status", equalTo("ENABLED"));

        given().contentType("application/json").header("Authorization", auth(member)).body("{}")
                .post("/disable").then().statusCode(200)
                .body("accounts[0].status", equalTo("ENABLED"));
        given().contentType("application/json").header("Authorization", auth(member))
                .body("{\"resourceTypes\":[]}")
                .post("/disable").then().statusCode(200)
                .body("accounts[0].status", equalTo("ENABLED"));
    }

    @Test
    void failedOrganizationUpdateDoesNotPartiallyMutateState() {
        String management = "940000000041";
        String administrator = "940000000042";
        createOrganization(management, administrator);
        designateAdministrator(management, administrator);

        given().contentType("application/json").header("Authorization", auth(administrator))
                .body("{\"autoEnable\":{\"ec2\":false,\"ecr\":false}}")
                .post("/organizationconfiguration/update").then().statusCode(200);
        given().contentType("application/json").header("Authorization", auth(administrator))
                .body("{\"autoEnable\":{\"ec2\":true}}")
                .post("/organizationconfiguration/update").then().statusCode(400)
                .body("__type", equalTo("ValidationException"));
        given().contentType("application/json").header("Authorization", auth(administrator)).body("{}")
                .post("/organizationconfiguration/describe").then().statusCode(200)
                .body("autoEnable.ec2", equalTo(false))
                .body("autoEnable.ecr", equalTo(false));
    }

    @Test
    void delegatedAdminCanBeDisabledByManagementAccount() {
        String management = "940000000051";
        String administrator = "940000000052";
        createOrganization(management, administrator);
        designateAdministrator(management, administrator);
        given().contentType("application/json").header("Authorization", auth(management))
                .body("{\"delegatedAdminAccountId\":\"" + administrator + "\"}")
                .post("/delegatedadminaccounts/disable").then().statusCode(200)
                .body("delegatedAdminAccountId", equalTo(administrator));
    }

    @Test
    void invalidAccountIdReturnsValidationException() {
        String management = "940000000061";
        organizationsService.createOrganization(management, "ALL");
        given().contentType("application/json").header("Authorization", auth(management))
                .body("{\"delegatedAdminAccountId\":\"bad\"}")
                .post("/delegatedadminaccounts/enable").then().statusCode(400)
                .body("__type", equalTo("ValidationException"));
    }

    private void createOrganization(String managementAccountId, String... members) {
        organizationsService.createOrganization(managementAccountId, "ALL");
        for (String member : members) {
            Handshake handshake = organizationsService.inviteAccountToOrganization(
                    managementAccountId, member, "ACCOUNT", null, null);
            organizationsService.acceptHandshake(member, handshake.getId());
        }
    }

    private void designateAdministrator(String managementAccountId, String administratorAccountId) {
        given().contentType("application/json").header("Authorization", auth(managementAccountId))
                .body("{\"delegatedAdminAccountId\":\"" + administratorAccountId + "\"}")
                .post("/delegatedadminaccounts/enable").then().statusCode(200);
    }

    private static String auth(String accountId) {
        return "AWS4-HMAC-SHA256 Credential=" + accountId + "/20260101/us-east-1/inspector2/aws4_request";
    }
}
