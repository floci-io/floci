package io.floci.aws.services.account;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.OrganizationsRequests;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.time.Instant;

import static io.floci.aws.services.account.AccountNameRequests.accountNameRequest;
import static io.floci.aws.services.account.AccountRequests.account;
import static io.floci.aws.services.account.AccountRequests.textedMessages;
import static io.floci.aws.services.account.AlternateContactRequests.alternateContactRequest;
import static io.floci.aws.services.account.ContactInformationRequests.contactInformationRequest;
import static io.floci.aws.services.account.ContactInformationRequests.contactOf;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.hasKey;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.matchesPattern;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.notNullValue;

/** Requests that name an {@code AccountId}, sent by the accounts of one organization. */
@QuarkusTest
class AccountOrganizationsContextIntegrationTest {
    /** The management account of an organization of this class's own, which no other test uses. */
    private static final String MANAGEMENT = "731000826800";
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private static final String LISTED_REGIONS = "DescribeRegionsResponse.regionInfo.item.regionName";

    private static String delegatedAdministrator;
    private static String member;

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    /** Once for the class, from a test's own setup: the port is not known before the first test. */
    @BeforeEach
    void createOrganizationWithADelegatedAdministrator() {
        if (delegatedAdministrator != null) {
            return;
        }
        organizations("CreateOrganization", "{\"FeatureSet\":\"ALL\"}");
        member = createAccount("account-member");
        String administrator = createAccount("account-delegated-admin");
        organizations("EnableAWSServiceAccess", "{\"ServicePrincipal\":\"account.amazonaws.com\"}");
        organizations("RegisterDelegatedAdministrator", "{\"AccountId\":\"" + administrator
                + "\",\"ServicePrincipal\":\"account.amazonaws.com\"}");
        delegatedAdministrator = administrator;
    }

    @Test
    void delegatedAdministratorReachesAMemberAccount() {
        account(delegatedAdministrator, "/putAlternateContact", alternateContact(member)).statusCode(200);

        account(member, "/getAlternateContact", "{\"AlternateContactType\":\"SECURITY\"}")
                .statusCode(200).body("AlternateContact.EmailAddress", equalTo("security@example.com"));
    }

    @Test
    void delegatedAdministratorVerifiesAMemberAccountsPhoneNumber() {
        String phoneNumber = "+1206555" + member.substring(member.length() - 4);
        ObjectNode contact = contactInformationRequest().put("AccountId", member);
        contactOf(contact).put("PhoneNumber", phoneNumber);
        account(delegatedAdministrator, "/putContactInformation", contact.toString()).statusCode(200);

        account(delegatedAdministrator, "/sendPhoneNumberVerification", "{\"AccountId\":\"" + member + "\"}")
                .statusCode(200).body("Status", equalTo("PENDING"));
        // The SMS is kept for the member account whose contact it is, not for the account that asked for it.
        textedMessages(delegatedAdministrator, phoneNumber).body("messages", hasSize(0));
        String message = textedMessages(member, phoneNumber).body("messages", hasSize(1))
                .extract().path("messages[0].Message");
        account(delegatedAdministrator, "/verifyPhoneNumber", "{\"AccountId\":\"" + member + "\",\"Otp\":\""
                + message.substring(message.length() - 6) + "\"}")
                .statusCode(200).body("Status", equalTo("VERIFIED"));

        account(member, "/getContactInformation", "{}").statusCode(200)
                .body("VerificationStatus", equalTo("VERIFIED"));
    }

    @Test
    void delegatedAdministratorCannotNameTheManagementAccount() {
        String target = "{\"AccountId\":\"" + MANAGEMENT + "\",\"AlternateContactType\":\"SECURITY\"}";

        refused(account(delegatedAdministrator, "/putAlternateContact", alternateContact(MANAGEMENT)));
        refused(account(delegatedAdministrator, "/getAlternateContact", target));
        refused(account(delegatedAdministrator, "/deleteAlternateContact", target));
        refused(account(delegatedAdministrator, "/putContactInformation",
                contactInformationRequest().put("AccountId", MANAGEMENT).toString()));
        refused(account(delegatedAdministrator, "/getContactInformation", "{\"AccountId\":\"" + MANAGEMENT + "\"}"));
        refused(account(delegatedAdministrator, "/putAccountName",
                accountNameRequest(MANAGEMENT, "Management").toString()));
        refused(account(delegatedAdministrator, "/getAccountInformation", "{\"AccountId\":\"" + MANAGEMENT + "\"}"));
    }

    @Test
    void aMemberAccountsPrimaryEmailIsUpdatedWithThePasscodeSentToTheNewAddress() {
        String changing = createAccount("account-new-email");
        String target = "{\"AccountId\":\"" + changing + "\"}";
        String email = "moved-" + changing + "@example.com";
        String update = "{\"AccountId\":\"" + changing + "\",\"PrimaryEmail\":\"" + email + "\"";
        String current = account(delegatedAdministrator, "/getPrimaryEmail", target).statusCode(200)
                .extract().path("PrimaryEmail");
        account(MANAGEMENT, "/getPrimaryEmailUpdateStatus", target)
                .statusCode(404).body("__type", equalTo("ResourceNotFoundException"));
        account(MANAGEMENT, "/startPrimaryEmailUpdate",
                "{\"AccountId\":\"" + changing + "\",\"PrimaryEmail\":\"" + current + "\"}")
                .statusCode(409).body("__type", equalTo("ConflictException"));

        account(delegatedAdministrator, "/startPrimaryEmailUpdate", update + "}")
                .statusCode(200).body("Status", equalTo("PENDING"));
        account(MANAGEMENT, "/getPrimaryEmailUpdateStatus", target)
                .statusCode(200).body("Status", equalTo("PENDING")).body("UpdatedAt", notNullValue());
        String text = mailedTo(changing, email);
        String passcode = text.substring(text.length() - 6);
        String wrong = passcode.equals("000000") ? "000001" : "000000";
        account(MANAGEMENT, "/acceptPrimaryEmailUpdate", update + ",\"Otp\":\"" + wrong + "\"}")
                .statusCode(400).body("__type", equalTo("ValidationException"));
        account(MANAGEMENT, "/acceptPrimaryEmailUpdate", update.replace("moved-", "other-") + ",\"Otp\":\""
                + passcode + "\"}").statusCode(400).body("__type", equalTo("ValidationException"));
        account(MANAGEMENT, "/acceptPrimaryEmailUpdate", update + ",\"Otp\":\"" + passcode + "\"}")
                .statusCode(200).body("Status", equalTo("ACCEPTED"));

        account(MANAGEMENT, "/getPrimaryEmailUpdateStatus", target)
                .statusCode(200).body("Status", equalTo("COMPLETED"));
        account(MANAGEMENT, "/getPrimaryEmail", target).statusCode(200).body("PrimaryEmail", equalTo(email));
        organizations("DescribeAccount", target).body("Account.Email", equalTo(email));
        account(MANAGEMENT, "/acceptPrimaryEmailUpdate", update + ",\"Otp\":\"" + passcode + "\"}")
                .statusCode(404).body("__type", equalTo("ResourceNotFoundException"));
        account(changing, "/getPrimaryEmail", target)
                .statusCode(403).body("__type", equalTo("AccessDeniedException"))
                .body("message", containsString("not the management account or a delegated administrator"));
    }

    @Test
    void aRegionEnabledForAMemberIsListedByItsDescribeRegions() {
        String request = "{\"AccountId\":\"" + member + "\",\"RegionName\":\"ap-east-1\"}";
        account(MANAGEMENT, "/enableRegion", request).statusCode(200).body(equalTo(""));
        account(member, "/getRegionOptStatus", "{\"RegionName\":\"ap-east-1\"}").statusCode(200)
                .body("RegionName", equalTo("ap-east-1")).body("RegionOptStatus", equalTo("ENABLED"));
        describeRegions(member).body(regionStatus("ap-east-1"), equalTo("opted-in"));
        describeRegions(MANAGEMENT).body(LISTED_REGIONS, not(hasItem("ap-east-1")));

        account(MANAGEMENT, "/disableRegion", request).statusCode(200);
        describeRegions(member).body(LISTED_REGIONS, not(hasItem("ap-east-1")));
        account(member, "/listRegions", "{\"RegionOptStatusContains\":[\"DISABLED\"]}").statusCode(200)
                .body("Regions.RegionName", hasItem("ap-east-1"))
                .body("Regions.RegionName", not(hasItem("us-east-1")));
    }

    @Test
    void theGovCloudAccountOfAStandardAccountIsReported() {
        String created = organizations("CreateGovCloudAccount",
                "{\"Email\":\"gov-" + MANAGEMENT + "@example.com\",\"AccountName\":\"gov\"}")
                .extract().path("CreateAccountStatus.AccountId");
        account(MANAGEMENT, "/getGovCloudAccountInformation", "{\"StandardAccountId\":\"" + created + "\"}")
                .statusCode(200).body("AccountState", equalTo("ACTIVE"))
                .body("GovCloudAccountId", matchesPattern("[0-9]{12}")).body("GovCloudAccountId", not(created));
        account(member, "/getGovCloudAccountInformation", "{}").statusCode(404)
                .body("__type", equalTo("ResourceNotFoundException"))
                .body("message", equalTo("GovCloud Account ID not found for Standard Account - " + member + "."));
    }

    private static String mailedTo(String account, String email) {
        return given().header("Authorization", EnforcementFixtures.auth(account, "ses")).get("/_aws/ses").then()
                .statusCode(200)
                .extract().path("messages.find { it.Destination.ToAddresses == ['" + email + "'] }.Body.text_part");
    }

    private static ValidatableResponse describeRegions(String account) {
        return given().header("Authorization", EnforcementFixtures.auth(account, "ec2"))
                .formParam("Action", "DescribeRegions").formParam("Version", "2016-11-15").post("/").then()
                .statusCode(200);
    }

    private static String regionStatus(String region) {
        return "DescribeRegionsResponse.regionInfo.item.find { it.regionName == '" + region + "' }.optInStatus";
    }

    @Test
    void managementAccountCannotNameItself() {
        refused(account(MANAGEMENT, "/putAlternateContact", alternateContact(MANAGEMENT)));
    }

    @Test
    void memberAccountIsDescribedByItsOrganizationRecord() throws Exception {
        JsonNode described = describeAccount(member);

        account(delegatedAdministrator, "/getAccountInformation", "{\"AccountId\":\"" + member + "\"}")
                .statusCode(200)
                .body("AccountId", equalTo(member))
                .body("AccountName", equalTo("account-member"))
                .body("AccountCreatedDate",
                        equalTo(Instant.ofEpochSecond(JsonNodes.longValue(described.path("JoinedTimestamp"))).toString()))
                .body("AccountState", equalTo("ACTIVE"));
    }

    @Test
    void managementAccountHasNoCreationDate() throws Exception {
        account(MANAGEMENT, "/getAccountInformation", "{}").statusCode(200)
                .body("AccountId", equalTo(MANAGEMENT))
                .body("AccountName", equalTo(describeAccount(MANAGEMENT).path("Name").stringValue()))
                .body("AccountState", equalTo("ACTIVE"))
                .body("$", not(hasKey("AccountCreatedDate")));
    }

    @Test
    void renamingAMemberAccountShowsInDescribeAccount() {
        String renamed = createAccount("account-to-rename");

        account(MANAGEMENT, "/putAccountName", accountNameRequest(renamed, "Renamed Member").toString())
                .statusCode(200).body(equalTo(""));

        organizations("DescribeAccount", "{\"AccountId\":\"" + renamed + "\"}")
                .body("Account.Name", equalTo("Renamed Member"));
        organizations("ListAccounts", "{}")
                .body("Accounts.find { it.Id == '" + renamed + "' }.Name", equalTo("Renamed Member"));
        account(renamed, "/getAccountInformation", "{}").statusCode(200)
                .body("AccountName", equalTo("Renamed Member"));
    }

    @Test
    void nameOutlivesTheOrganization() {
        String leaving = createAccount("account-to-remove");
        account(delegatedAdministrator, "/putAccountName", accountNameRequest(leaving, "Former Member").toString())
                .statusCode(200);

        organizations("RemoveAccountFromOrganization", "{\"AccountId\":\"" + leaving + "\"}");

        account(leaving, "/getAccountInformation", "{}").statusCode(200)
                .body("AccountName", equalTo("Former Member"))
                .body("AccountState", equalTo("ACTIVE"))
                .body("$", not(hasKey("AccountCreatedDate")));
    }

    @Test
    void removedAccountKeepsTheNameItWasCreatedWith() {
        String removed = createAccount("account-removed-unnamed");

        organizations("RemoveAccountFromOrganization", "{\"AccountId\":\"" + removed + "\"}");

        account(removed, "/getAccountInformation", "{}").statusCode(200)
                .body("AccountName", equalTo("account-removed-unnamed"));
    }

    @Test
    void accountThatLeavesKeepsItsName() {
        String leaving = createAccount("account-that-leaves");

        OrganizationsRequests.request(leaving, "LeaveOrganization", "{}").when().post("/").then().statusCode(200);

        account(leaving, "/getAccountInformation", "{}").statusCode(200)
                .body("AccountName", equalTo("account-that-leaves"));
    }

    @Test
    void managementAccountRenamesItselfWithoutAnAccountId() {
        account(MANAGEMENT, "/putAccountName", accountNameRequest("Management Account").toString())
                .statusCode(200);

        organizations("DescribeAccount", "{\"AccountId\":\"" + MANAGEMENT + "\"}")
                .body("Account.Name", equalTo("Management Account"));
    }

    @Test
    void closedAccountReportsClosed() {
        String closing = createAccount("account-to-close");
        organizations("CloseAccount", "{\"AccountId\":\"" + closing + "\"}");

        account(MANAGEMENT, "/getAccountInformation", "{\"AccountId\":\"" + closing + "\"}")
                .statusCode(200).body("AccountState", equalTo("CLOSED"));
    }

    private static JsonNode describeAccount(String accountId) throws Exception {
        String body = organizations("DescribeAccount", "{\"AccountId\":\"" + accountId + "\"}").extract().asString();
        return MAPPER.readTree(body).path("Account");
    }

    private static void refused(ValidatableResponse response) {
        response.statusCode(403).body("__type", equalTo("AccessDeniedException"))
                .body("message", containsString("management account of the organization"));
    }

    private static String alternateContact(String accountId) {
        return alternateContactRequest().put("AccountId", accountId).toString();
    }

    private static String createAccount(String name) {
        return organizations("CreateAccount",
                "{\"Email\":\"" + name + "@example.com\",\"AccountName\":\"" + name + "\"}")
                .body("CreateAccountStatus.State", equalTo("SUCCEEDED"))
                .extract().path("CreateAccountStatus.AccountId");
    }

    private static ValidatableResponse organizations(String action, String body) {
        return OrganizationsRequests.request(MANAGEMENT, action, body).when().post("/").then().statusCode(200);
    }
}
