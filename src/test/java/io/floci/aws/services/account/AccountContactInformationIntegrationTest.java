package io.floci.aws.services.account;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.concurrent.atomic.AtomicInteger;

import static io.floci.aws.services.account.AccountRequests.account;
import static io.floci.aws.services.account.AccountRequests.textedMessages;
import static io.floci.aws.services.account.ContactInformationRequests.contactInformationRequest;
import static io.floci.aws.services.account.ContactInformationRequests.contactOf;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasKey;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.matchesPattern;
import static org.hamcrest.Matchers.not;

@QuarkusTest
class AccountContactInformationIntegrationTest {
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private static final AtomicInteger ACCOUNTS = new AtomicInteger();

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @Test
    void putThenGetReturnsTheContactAndItsVerificationStatus() {
        String account = newAccount();
        ObjectNode request = contactInformationRequest();
        contactOf(request).put("CompanyName", "Example Corp");

        put(account, request).statusCode(200).body(equalTo(""));

        get(account, "{}").statusCode(200)
                .body("ContactInformation.FullName", equalTo("Jane Doe"))
                .body("ContactInformation.AddressLine1", equalTo("1 Main St"))
                .body("ContactInformation.City", equalTo("Seattle"))
                .body("ContactInformation.StateOrRegion", equalTo("WA"))
                .body("ContactInformation.PostalCode", equalTo("98101"))
                .body("ContactInformation.CountryCode", equalTo("US"))
                .body("ContactInformation.PhoneNumber", equalTo("+12065550100"))
                .body("ContactInformation.CompanyName", equalTo("Example Corp"))
                .body("ContactInformation", not(hasKey("AddressLine2")))
                .body("ContactInformation", not(hasKey("WebsiteUrl")))
                .body("VerificationStatus", equalTo("UNVERIFIED"));
    }

    @Test
    void putReplacesTheStoredContact() {
        String account = newAccount();
        ObjectNode first = contactInformationRequest();
        contactOf(first).put("CompanyName", "Example Corp");
        put(account, first).statusCode(200);

        ObjectNode second = contactInformationRequest();
        contactOf(second).put("FullName", "John Roe");
        put(account, second).statusCode(200);

        get(account, "{}").statusCode(200)
                .body("ContactInformation.FullName", equalTo("John Roe"))
                .body("ContactInformation", not(hasKey("CompanyName")));
    }

    @Test
    void getBeforePutReturnsResourceNotFound() {
        get(newAccount(), "{}").statusCode(404).body("__type", equalTo("ResourceNotFoundException"));
    }

    @Test
    void contactsAreIsolatedByCallerAccount() {
        String owner = newAccount();
        put(owner, contactInformationRequest()).statusCode(200);

        get(owner, "{}").statusCode(200);
        get(newAccount(), "{}").statusCode(404).body("__type", equalTo("ResourceNotFoundException"));
    }

    @Test
    void putWithoutContactInformationReturnsValidationException() {
        put(newAccount(), MAPPER.createObjectNode())
                .statusCode(400).body("__type", equalTo("ValidationException"));
    }

    @Test
    void putWithNonStructureContactInformationReturnsSerializationException() {
        ObjectNode request = MAPPER.createObjectNode();
        request.put("ContactInformation", "Jane Doe");

        put(newAccount(), request).statusCode(400).body("__type", equalTo("SerializationException"));
    }

    @Test
    void nonObjectRequestBodyReturnsSerializationException() {
        String caller = newAccount();
        put(caller, contactInformationRequest()).statusCode(200);

        get(caller, "[]").statusCode(400).body("__type", equalTo("SerializationException"));
        account(caller, "/putContactInformation", "[]")
                .statusCode(400).body("__type", equalTo("SerializationException"));
    }

    @Test
    void rejectedPutKeepsThePreviousContact() {
        String account = newAccount();
        put(account, contactInformationRequest()).statusCode(200);
        ObjectNode invalid = contactInformationRequest();
        contactOf(invalid).put("FullName", "John Roe");
        contactOf(invalid).put("PhoneNumber", "12065550100");

        put(account, invalid).statusCode(400).body("__type", equalTo("ValidationException"));

        get(account, "{}").statusCode(200).body("ContactInformation.FullName", equalTo("Jane Doe"));
    }

    @Test
    void putRequiresStateOrRegionForTheUnitedStates() {
        ObjectNode request = contactInformationRequest();
        contactOf(request).remove("StateOrRegion");

        put(newAccount(), request).statusCode(400).body("__type", equalTo("ValidationException"));
    }

    @Test
    void nonStringAccountIdReturnsSerializationException() {
        String account = newAccount();
        ObjectNode request = contactInformationRequest();
        request.put("AccountId", 123456789012L);

        put(account, request).statusCode(400).body("__type", equalTo("SerializationException"));
        get(account, "{\"AccountId\":123456789012}")
                .statusCode(400).body("__type", equalTo("SerializationException"));
    }

    @Test
    void anotherAccountIsRefusedOutsideAnOrganization() {
        String account = newAccount();
        ObjectNode request = contactInformationRequest();
        request.put("AccountId", "111122223333");

        put(account, request).statusCode(403).body("__type", equalTo("AccessDeniedException"));
        get(account, "{\"AccountId\":\"111122223333\"}")
                .statusCode(403).body("__type", equalTo("AccessDeniedException"));
    }

    @Test
    void sendPhoneNumberVerificationTextsAPasscodeThatVerifyPhoneNumberAccepts() {
        String account = newAccount();
        String phoneNumber = phoneNumberOf(account);
        put(account, contactWithPhoneNumber(phoneNumber)).statusCode(200);

        account(account, "/sendPhoneNumberVerification", "{}").statusCode(200)
                .body("Status", equalTo("PENDING"));
        // The SMS is kept for the account whose contact it is, which the request's credentials name.
        String message = textedMessages(account, phoneNumber)
                .body("messages", hasSize(1))
                .body("messages[0].Region", equalTo("us-east-1"))
                .body("messages[0].Message", matchesPattern("Your verification code is [0-9]{6}"))
                .extract().path("messages[0].Message");
        get(account, "{}").statusCode(200).body("VerificationStatus", equalTo("UNVERIFIED"));

        verify(account, message.substring(message.length() - 6)).statusCode(200)
                .body("Status", equalTo("VERIFIED"));
        get(account, "{}").statusCode(200).body("VerificationStatus", equalTo("VERIFIED"));
    }

    @Test
    void verifyPhoneNumberAfterThePhoneNumberChangedReturnsConflictException() {
        String account = newAccount();
        String phoneNumber = phoneNumberOf(account);
        put(account, contactWithPhoneNumber(phoneNumber)).statusCode(200);
        account(account, "/sendPhoneNumberVerification", "{}").statusCode(200);
        String message = textedMessages(account, phoneNumber).body("messages", hasSize(1))
                .extract().path("messages[0].Message");

        put(account, contactWithPhoneNumber("+1425555" + phoneNumber.substring(phoneNumber.length() - 4)))
                .statusCode(200);

        verify(account, message.substring(message.length() - 6))
                .statusCode(409).body("__type", equalTo("ConflictException"));
        get(account, "{}").statusCode(200).body("VerificationStatus", equalTo("UNVERIFIED"));
    }

    @Test
    void verifyPhoneNumberWithoutAPasscodeSentReturnsValidationException() {
        String account = newAccount();
        put(account, contactInformationRequest()).statusCode(200);

        verify(account, "123456").statusCode(400).body("__type", equalTo("ValidationException"));
    }

    @Test
    void verifyPhoneNumberRejectsAnOtpOutsideTheModel() {
        String account = newAccount();
        put(account, contactInformationRequest()).statusCode(200);

        verify(account, "12345").statusCode(400).body("__type", equalTo("ValidationException"));
        account(account, "/verifyPhoneNumber", "{}").statusCode(400).body("__type", equalTo("ValidationException"));
    }

    @Test
    void phoneVerificationWithoutContactInformationReturnsResourceNotFound() {
        String account = newAccount();

        account(account, "/sendPhoneNumberVerification", "{}")
                .statusCode(404).body("__type", equalTo("ResourceNotFoundException"));
        verify(account, "123456").statusCode(404).body("__type", equalTo("ResourceNotFoundException"));
    }

    @Test
    void sendPhoneNumberVerificationRefusesANumberThatCannotReceiveSms() {
        String account = newAccount();
        put(account, contactWithPhoneNumber("+0 206 555 0100")).statusCode(200);

        account(account, "/sendPhoneNumberVerification", "{}")
                .statusCode(400).body("__type", equalTo("ValidationException"));
    }

    @Test
    void phoneVerificationForAnotherAccountIsRefusedOutsideAnOrganization() {
        String account = newAccount();
        put(account, contactInformationRequest()).statusCode(200);

        account(account, "/sendPhoneNumberVerification", "{\"AccountId\":\"111122223333\"}")
                .statusCode(403).body("__type", equalTo("AccessDeniedException"));
        account(account, "/verifyPhoneNumber", "{\"AccountId\":\"111122223333\",\"Otp\":\"123456\"}")
                .statusCode(403).body("__type", equalTo("AccessDeniedException"));
    }

    /**
     * Contact information cannot be deleted, so every test acts on an account of its own. A 12-digit access key
     * ID is the account ID a request acts as.
     */
    private static String newAccount() {
        return String.format("7310008259%02d", ACCOUNTS.incrementAndGet());
    }

    /** A phone number of the account's own, so the SMS read back is the one its request sent. */
    private static String phoneNumberOf(String account) {
        return "+1206555" + account.substring(account.length() - 4);
    }

    private static ObjectNode contactWithPhoneNumber(String phoneNumber) {
        ObjectNode request = contactInformationRequest();
        contactOf(request).put("PhoneNumber", phoneNumber);
        return request;
    }

    private static ValidatableResponse verify(String caller, String otp) {
        ObjectNode request = MAPPER.createObjectNode();
        request.put("Otp", otp);
        return account(caller, "/verifyPhoneNumber", request.toString());
    }

    private static ValidatableResponse put(String caller, ObjectNode request) {
        return account(caller, "/putContactInformation", request.toString());
    }

    private static ValidatableResponse get(String caller, String body) {
        return account(caller, "/getContactInformation", body);
    }
}
