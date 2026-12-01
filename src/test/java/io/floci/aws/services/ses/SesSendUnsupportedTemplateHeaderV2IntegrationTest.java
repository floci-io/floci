package io.floci.aws.services.ses;

import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.Collections;

import static io.floci.aws.services.ses.SesV2Requests.DESTINATION;
import static io.floci.aws.services.ses.SesV2Requests.ENTRY;
import static io.floci.aws.services.ses.SesV2Requests.TO;
import static io.floci.aws.services.ses.SesV2Requests.post;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.startsWith;

/**
 * SES V2 refuses a header SES sets itself in {@code Content.Template.Headers} of SendEmail and in
 * the default and replacement headers of SendBulkEmail, for the whole call and ahead of the
 * configuration set lookup and the sender verification.
 */
@QuarkusTest
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class SesSendUnsupportedTemplateHeaderV2IntegrationTest {

    private static final String SENDER = "template-header-sender@example.com";
    private static final String UNVERIFIED_SENDER = "template-header-unverified@example.com";
    private static final String INLINE = "\"TemplateContent\": {\"Subject\": \"S {{n}}\", \"Text\": \"T {{n}}\"}";

    @Test
    @Order(1)
    void createSender() {
        post("/v2/email/identities", "{\"EmailIdentity\": \"" + SENDER + "\"}").statusCode(200);
    }

    @ParameterizedTest
    @ValueSource(strings = {"From", "content-disposition"})
    void templateHeader_isRefusedWithItsNameAsSent(String name) {
        sendTemplate(UNVERIFIED_SENDER, "", INLINE + ", \"TemplateData\": \"{}\"", name)
                .statusCode(400)
                .header("x-amzn-ErrorType", equalTo("BadRequestException"))
                .body("message", equalTo("Header <" + name + "> is not supported"));
    }

    @Test
    void templateHeader_isRefusedBeforeAMissingStoredTemplate() {
        sendTemplate(UNVERIFIED_SENDER, "",
                "\"TemplateName\": \"template-header-missing\", \"TemplateData\": \"{}\"", "From")
                .statusCode(400)
                .body("message", equalTo("Header <From> is not supported"));
    }

    @Test
    void templateHeader_isRefusedBeforeAnUnknownConfigurationSet() {
        sendTemplate(SENDER, "\"ConfigurationSetName\": \"template-header-missing-set\",",
                INLINE + ", \"TemplateData\": \"{}\"", "From")
                .statusCode(400)
                .body("message", equalTo("Header <From> is not supported"));
    }

    @Test
    void templateHeader_isRefusedWithoutTemplateData() {
        sendTemplate(UNVERIFIED_SENDER, "", INLINE, "From")
                .statusCode(400)
                .body("message", equalTo("Header <From> is not supported"));
    }

    @Test
    void templateHeader_isRefusedBeforeIncompleteInlineContent() {
        sendTemplate(UNVERIFIED_SENDER, "",
                "\"TemplateContent\": {\"Text\": \"T\"}, \"TemplateData\": \"{}\"", "From")
                .statusCode(400)
                .body("message", equalTo("Header <From> is not supported"));
    }

    @Test
    void templateHeader_isRefusedBeforeAMissingSender() {
        post("/v2/email/outbound-emails", """
                {%s,
                 "Content": {"Template": {%s, "TemplateData": "{}", "Headers": %s}}}
                """.formatted(DESTINATION, INLINE, headers("From")))
                .statusCode(400)
                .body("message", equalTo("Header <From> is not supported"));
    }

    @Test
    void supportedTemplateHeader_leavesAnUnverifiedSenderToAnswer() {
        sendTemplate(UNVERIFIED_SENDER, "", INLINE + ", \"TemplateData\": \"{}\"", "X-Custom")
                .statusCode(400)
                .header("x-amzn-ErrorType", equalTo("MessageRejected"))
                .body("message", startsWith("Email address is not verified."));
    }

    @Test
    void supportedTemplateHeader_isSent() {
        String messageId = sendTemplate(SENDER, "", INLINE + ", \"TemplateData\": \"{\\\"n\\\": \\\"1\\\"}\"",
                "X-Custom")
                .statusCode(200)
                .extract().path("MessageId");

        assertCapturedHeader(messageId, "X-Custom");
    }

    @Test
    void bulkDefaultHeader_failsTheWholeCall() {
        sendBulk(UNVERIFIED_SENDER, "", ", \"Headers\": " + headers("From"), ENTRY)
                .statusCode(400)
                .header("x-amzn-ErrorType", equalTo("BadRequestException"))
                .body("message", equalTo("Header <From> is not supported"));
    }

    @Test
    void bulkDefaultHeader_isRefusedWithoutDefaultTemplateData() {
        post("/v2/email/outbound-bulk-emails", """
                {"FromEmailAddress": "%s",
                 "DefaultContent": {"Template": {%s, "Headers": %s}},
                 "BulkEmailEntries": [%s]}
                """.formatted(UNVERIFIED_SENDER, INLINE, headers("From"), ENTRY))
                .statusCode(400)
                .body("message", equalTo("Header <From> is not supported"));
    }

    @Test
    void bulkDefaultHeader_isRefusedBeforeAMissingSender() {
        post("/v2/email/outbound-bulk-emails", """
                {"DefaultContent": {"Template": {%s, "TemplateData": "{}", "Headers": %s}},
                 "BulkEmailEntries": [%s]}
                """.formatted(INLINE, headers("From"), ENTRY))
                .statusCode(400)
                .body("message", equalTo("Header <From> is not supported"));
    }

    @Test
    void bulkDefaultHeader_isRefusedBeforeTheDestinationCount() {
        sendBulk(UNVERIFIED_SENDER, "", ", \"Headers\": " + headers("From"), String.join(", ", Collections.nCopies(51, ENTRY)))
                .statusCode(400)
                .body("message", equalTo("Header <From> is not supported"));
    }

    @Test
    void bulkDefaultHeader_isRefusedBeforeAnAllEmptyBulk() {
        sendBulk(UNVERIFIED_SENDER, "", ", \"Headers\": " + headers("From"), "{\"Destination\": {}}")
                .statusCode(400)
                .body("message", equalTo("Header <From> is not supported"));
    }

    @Test
    void bulkReplacementHeader_isRefusedBeforeAnEarlierEntrysTemplateData() {
        String invalidData = "{\"Destination\": {\"ToAddresses\": [\"" + TO + "\"]}, \"ReplacementEmailContent\": "
                + "{\"ReplacementTemplate\": {\"ReplacementTemplateData\": \"not json\"}}}";
        sendBulk(UNVERIFIED_SENDER, "", "", invalidData + ", " + replacementEntry("From"))
                .statusCode(400)
                .body("message", equalTo("Header <From> is not supported"));
    }

    @Test
    void bulkReplacementHeader_failsTheWholeCall() {
        sendBulk(UNVERIFIED_SENDER, "", "", ENTRY + ", " + replacementEntry("Message-ID"))
                .statusCode(400)
                .header("x-amzn-ErrorType", equalTo("BadRequestException"))
                .body("message", equalTo("Header <Message-ID> is not supported"));
    }

    @Test
    void bulkReplacementHeader_isRefusedBeforeAnUnknownConfigurationSet() {
        sendBulk(SENDER, "\"ConfigurationSetName\": \"template-header-missing-set\",", "",
                replacementEntry("From"))
                .statusCode(400)
                .body("message", equalTo("Header <From> is not supported"));
    }

    @Test
    void supportedBulkReplacementHeader_leavesAnUnverifiedSenderToAnswer() {
        sendBulk(UNVERIFIED_SENDER, "", "", replacementEntry("X-Custom"))
                .statusCode(400)
                .header("x-amzn-ErrorType", equalTo("MessageRejected"))
                .body("message", startsWith("Email address is not verified."));
    }

    @Test
    void supportedBulkHeaders_areSent() {
        String messageId = sendBulk(SENDER, "", ", \"Headers\": " + headers("X-Default"),
                replacementEntry("X-Custom"))
                .statusCode(200)
                .body("BulkEmailEntryResults[0].Status", equalTo("SUCCESS"))
                .extract().path("BulkEmailEntryResults[0].MessageId");

        assertCapturedHeader(messageId, "X-Default");
        assertCapturedHeader(messageId, "X-Custom");
    }

    private static void assertCapturedHeader(String messageId, String name) {
        given().when().get("/_aws/ses?id=" + messageId).then().statusCode(200)
                .body("messages[0].Headers.find { it.Name == '" + name + "' }.Value", equalTo("probe-value"));
    }

    private static String headers(String name) {
        return "[{\"Name\": \"" + name + "\", \"Value\": \"probe-value\"}]";
    }

    private static String replacementEntry(String headerName) {
        return "{\"Destination\": {\"ToAddresses\": [\"" + TO + "\"]}, \"ReplacementHeaders\": "
                + headers(headerName) + "}";
    }

    private static ValidatableResponse sendTemplate(String sender, String extraMember, String template,
            String headerName) {
        return post("/v2/email/outbound-emails", """
                {"FromEmailAddress": "%s",
                 %s
                 %s,
                 "Content": {"Template": {%s, "Headers": %s}}}
                """.formatted(sender, extraMember, DESTINATION, template, headers(headerName)));
    }

    private static ValidatableResponse sendBulk(String sender, String extraMember, String defaultHeaders,
            String entries) {
        return post("/v2/email/outbound-bulk-emails", """
                {"FromEmailAddress": "%s",
                 %s
                 "DefaultContent": {"Template": {%s, "TemplateData": "{\\"n\\": \\"1\\"}"%s}},
                 "BulkEmailEntries": [%s]}
                """.formatted(sender, extraMember, INLINE, defaultHeaders, entries));
    }
}
