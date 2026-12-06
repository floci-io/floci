package com.floci.test;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.services.account.AccountClient;
import software.amazon.awssdk.services.account.model.ContactInformation;
import software.amazon.awssdk.services.account.model.GetContactInformationResponse;
import software.amazon.awssdk.services.account.model.PhoneNumberVerificationStatus;
import software.amazon.awssdk.services.account.model.ValidationException;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.ThreadLocalRandom;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assumptions.assumeFalse;

@DisplayName("AWS Account Management contact information")
class AccountContactInformationTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final HttpClient HTTP = HttpClient.newHttpClient();

    @Test
    void putAndGetContactInformationUseAwsSdk() {
        assumeFalse(TestFixtures.isRealAws(), "Writes emulator account contact state");

        try (AccountClient account = TestFixtures.accountClient()) {
            account.putContactInformation(request -> request
                    .contactInformation(contact().companyName("Example Corp").build()));

            GetContactInformationResponse response = account.getContactInformation(request -> { });
            ContactInformation information = response.contactInformation();
            assertThat(information).isNotNull();
            assertThat(information.fullName()).isEqualTo("Jane Doe");
            assertThat(information.addressLine1()).isEqualTo("1 Main St");
            assertThat(information.addressLine2()).isNull();
            assertThat(information.city()).isEqualTo("Seattle");
            assertThat(information.stateOrRegion()).isEqualTo("WA");
            assertThat(information.postalCode()).isEqualTo("98101");
            assertThat(information.countryCode()).isEqualTo("US");
            assertThat(information.phoneNumber()).isEqualTo("+12065550100");
            assertThat(information.companyName()).isEqualTo("Example Corp");
            assertThat(response.verificationStatus()).isEqualTo(PhoneNumberVerificationStatus.UNVERIFIED);
        }
    }

    @Test
    void putContactInformationSurfacesValidationExceptionThroughAwsSdk() {
        assumeFalse(TestFixtures.isRealAws(), "Asserts the emulator's validation message");

        try (AccountClient account = TestFixtures.accountClient()) {
            assertThatThrownBy(() -> account.putContactInformation(request -> request
                    .contactInformation(contact().phoneNumber("12065550100").build())))
                    .isInstanceOf(ValidationException.class)
                    .hasMessageContaining("PhoneNumber");
        }
    }

    @Test
    @DisplayName("verifies the primary contact's phone number with the texted passcode")
    void sendAndVerifyPhoneNumberUseAwsSdk() throws Exception {
        assumeFalse(TestFixtures.isRealAws(), "Reads the passcode from the emulator's SMS inspection endpoint");

        // A number of this run's own, so the only SMS sent to it is the one this test reads back.
        String phoneNumber = "+1206" + ThreadLocalRandom.current().nextInt(1_000_000, 10_000_000);
        try (AccountClient account = TestFixtures.accountClient()) {
            account.putContactInformation(request -> request
                    .contactInformation(contact().phoneNumber(phoneNumber).build()));
            assertThat(account.getContactInformation(request -> { }).verificationStatus())
                    .isEqualTo(PhoneNumberVerificationStatus.UNVERIFIED);

            assertThat(account.sendPhoneNumberVerification(request -> { }).status())
                    .isEqualTo(PhoneNumberVerificationStatus.PENDING);
            String passcode = passcodeTextedTo(phoneNumber);

            assertThatThrownBy(() -> account.verifyPhoneNumber(request -> request.otp("12345")))
                    .isInstanceOf(ValidationException.class)
                    .hasMessageContaining("Otp");
            assertThat(account.verifyPhoneNumber(request -> request.otp(passcode)).status())
                    .isEqualTo(PhoneNumberVerificationStatus.VERIFIED);
            assertThat(account.getContactInformation(request -> { }).verificationStatus())
                    .isEqualTo(PhoneNumberVerificationStatus.VERIFIED);
        }
    }

    private static String passcodeTextedTo(String phoneNumber) throws Exception {
        URI uri = TestFixtures.endpoint()
                .resolve("/_aws/sns?phone=" + URLEncoder.encode(phoneNumber, StandardCharsets.UTF_8));
        HttpResponse<String> response = HTTP.send(
                HttpRequest.newBuilder().uri(uri).GET().timeout(Duration.ofSeconds(10)).build(),
                HttpResponse.BodyHandlers.ofString());
        JsonNode messages = JSON.readTree(response.body()).path("messages");
        assertThat(messages.size()).as("SMS sent to %s", phoneNumber).isEqualTo(1);
        String message = messages.get(0).path("Message").asText();
        assertThat(message).matches("Your verification code is [0-9]{6}");
        return message.substring(message.length() - 6);
    }

    private static ContactInformation.Builder contact() {
        return ContactInformation.builder()
                .fullName("Jane Doe")
                .addressLine1("1 Main St")
                .city("Seattle")
                .stateOrRegion("WA")
                .postalCode("98101")
                .countryCode("US")
                .phoneNumber("+12065550100");
    }
}
