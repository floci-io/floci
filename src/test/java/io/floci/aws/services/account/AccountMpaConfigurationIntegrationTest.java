package io.floci.aws.services.account;

import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.OrganizationsRequests;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import static io.floci.aws.services.account.AccountRequests.account;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.anEmptyMap;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasKey;
import static org.hamcrest.Matchers.matchesPattern;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.startsWith;

/** Multi-party approval of the management account of each test's own organization. */
@QuarkusTest
class AccountMpaConfigurationIntegrationTest {
    private static final String TIMESTAMP = "\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}:\\d{2}Z";

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @Test
    void aTeamIsAssociatedChangedAndRemoved() {
        String management = managementAccount("731000826901");
        get(management).body("$", anEmptyMap());

        put(management, team(management, "one"), "").statusCode(202)
                .body("NewTeamSessionArn", startsWith("arn:aws:mpa:us-east-1:" + management + ":session/one/"))
                .body("$", not(hasKey("CurrentTeamSessionArn")));
        get(management).body("MpaApprovalTeamArn", equalTo(team(management, "one")))
                .body("ProtectedActionsVersion", equalTo("V1"))
                .body("ConfigurationRequest.Operation", equalTo("PutMpaConfiguration"))
                .body("ConfigurationRequest.Status", equalTo("APPROVED"))
                .body("ConfigurationRequest.RequestedTeamArn", equalTo(team(management, "one")))
                .body("ConfigurationRequest.RequestedProtectedActionsVersion", equalTo("V1"))
                .body("ConfigurationRequest.StartedAt", matchesPattern(TIMESTAMP))
                .body("ConfigurationRequest.CompletedAt", matchesPattern(TIMESTAMP));

        put(management, team(management, "two"), "").statusCode(202)
                .body("CurrentTeamSessionArn", containsString(":session/one/"))
                .body("NewTeamSessionArn", containsString(":session/two/"));

        String session = account(management, "/deleteMpaConfiguration", "{}").statusCode(202)
                .body("MpaSessionArn", containsString(":session/two/")).extract().path("MpaSessionArn");
        get(management).body("$", not(hasKey("MpaApprovalTeamArn")))
                .body("$", not(hasKey("ProtectedActionsVersion")))
                .body("ConfigurationRequest.Operation", equalTo("DeleteMpaConfiguration"))
                .body("ConfigurationRequest.CurrentTeamSessionArn", equalTo(session))
                .body("ConfigurationRequest", not(hasKey("RequestedTeamArn")));
        account(management, "/deleteMpaConfiguration", "{}").statusCode(409)
                .body("__type", equalTo("ConflictException"));
    }

    @Test
    void aClientTokenRepeatsItsOwnRequestOnly() {
        String management = managementAccount("731000826902");
        String token = ",\"ClientToken\":\"t-1\",\"RequesterComment\":\"why\"";
        String session = put(management, team(management, "one"), token).statusCode(202)
                .extract().path("NewTeamSessionArn");

        put(management, team(management, "one"), token).statusCode(202).body("NewTeamSessionArn", equalTo(session));
        put(management, team(management, "one"), token.replace("why", "because")).statusCode(409)
                .body("__type", equalTo("ConflictException"));
        account(management, "/deleteMpaConfiguration", "{\"ClientToken\":\"t-1\"}").statusCode(409)
                .body("__type", equalTo("ConflictException"));
    }

    @Test
    void aTeamTheAccountCannotUseIsRefused() {
        String management = managementAccount("731000826903");
        put(management, team("731000826999", "one"), "").statusCode(400)
                .body("__type", equalTo("ValidationException"));
        put(management, "arn:aws:mpa:us-east-1:" + management + ":team/one", "").statusCode(400)
                .body("__type", equalTo("ValidationException"));
        put(management, team(management, "one"), "").statusCode(202);
        put(management, team(management, "one"), "").statusCode(400)
                .body("__type", equalTo("ValidationException"));
    }

    @Test
    void onlyAManagementAccountHasAConfiguration() {
        String outsider = "731000826904";
        account(outsider, "/getMpaConfiguration", "{}").statusCode(403)
                .body("__type", equalTo("AccessDeniedException"));
        put(outsider, team(outsider, "one"), "").statusCode(403).body("__type", equalTo("AccessDeniedException"));
        account(outsider, "/deleteMpaConfiguration", "{}").statusCode(403)
                .body("__type", equalTo("AccessDeniedException"));
    }

    @Test
    void aProtectedManagementAccountChangesItsOwnPrimaryEmailWithAnApproval() {
        String management = managementAccount("731000826905");
        String email = "new-root-" + management + "@example.com";
        account(management, "/getPrimaryEmail", "{}").statusCode(403)
                .body("__type", equalTo("AccessDeniedException"));
        put(management, team(management, "one"), "").statusCode(202);

        String session = changePrimaryEmail(management, email).statusCode(200)
                .body("Status", equalTo("PENDING_APPROVAL"))
                .body("MpaSessionArn", containsString(":session/one/")).extract().path("MpaSessionArn");

        account(management, "/getPrimaryEmailUpdateStatus", "{}").statusCode(200)
                .body("Status", equalTo("COMPLETED"))
                .body("MpaStatus.SessionArn", equalTo(session))
                .body("MpaStatus.Status", equalTo("APPROVED"));
        account(management, "/getPrimaryEmail", "{}").statusCode(200).body("PrimaryEmail", equalTo(email));
        OrganizationsRequests.request(management, "DescribeOrganization", "{}").post("/").then().statusCode(200)
                .body("Organization.MasterAccountEmail", equalTo(email));
    }

    /** The email is the account's, so its next organization has it, while the approval ends with the organization. */
    @Test
    void anOrganizationMadeAnewKeepsTheEmailAndNotTheApproval() {
        String management = managementAccount("731000826906");
        String email = "kept-root-" + management + "@example.com";
        put(management, team(management, "one"), "").statusCode(202);
        changePrimaryEmail(management, email).statusCode(200).body("Status", equalTo("PENDING_APPROVAL"));

        OrganizationsRequests.request(management, "DeleteOrganization", "{}").post("/").then().statusCode(200);
        account(management, "/getPrimaryEmail", "{}").statusCode(403);
        managementAccount(management);

        get(management).body("$", anEmptyMap());
        account(management, "/getPrimaryEmail", "{}").statusCode(403)
                .body("__type", equalTo("AccessDeniedException"));
        OrganizationsRequests.request(management, "DescribeOrganization", "{}").post("/").then().statusCode(200)
                .body("Organization.MasterAccountEmail", equalTo(email));
        put(management, team(management, "one"), "").statusCode(202)
                .body("$", not(hasKey("CurrentTeamSessionArn")));
    }

    private static ValidatableResponse changePrimaryEmail(String management, String email) {
        account(management, "/startPrimaryEmailUpdate", "{\"PrimaryEmail\":\"" + email + "\"}").statusCode(200);
        String mail = given().header("Authorization", EnforcementFixtures.auth(management, "ses"))
                .get("/_aws/ses").then().statusCode(200).extract().asString();
        String passcode = mail.replaceAll("(?s).*Your verification code is (\\d{6}).*", "$1");
        return account(management, "/acceptPrimaryEmailUpdate",
                "{\"PrimaryEmail\":\"" + email + "\",\"Otp\":\"" + passcode + "\"}");
    }

    private static String managementAccount(String accountId) {
        OrganizationsRequests.request(accountId, "CreateOrganization", "{\"FeatureSet\":\"ALL\"}").post("/").then()
                .statusCode(200);
        return accountId;
    }

    private static String team(String accountId, String name) {
        return "arn:aws:mpa:us-east-1:" + accountId + ":approval-team/" + name;
    }

    private static ValidatableResponse put(String caller, String teamArn, String members) {
        return account(caller, "/putMpaConfiguration",
                "{\"MpaApprovalTeamArn\":\"" + teamArn + "\",\"ProtectedActionsVersion\":\"V1\"" + members + "}");
    }

    private static ValidatableResponse get(String caller) {
        return account(caller, "/getMpaConfiguration", "{}").statusCode(200);
    }
}
