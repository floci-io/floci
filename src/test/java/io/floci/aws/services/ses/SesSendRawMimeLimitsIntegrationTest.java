package io.floci.aws.services.ses;

import io.floci.aws.core.common.MimeMessages;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.Base64;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;

/**
 * A raw message over the MIME parser's limits is refused as unparseable, not answered with a server error.
 * The sender and recipients are passed as parameters: an unreadable message has no headers to take them from,
 * so without them the send stops earlier, at the missing header.
 */
@QuarkusTest
class SesSendRawMimeLimitsIntegrationTest {

    private static final String SENDER = "mime-limits-sender@floci.test";
    private static final String TO = "success@simulator.amazonses.com";

    private static String rawWithParts(int parts) {
        StringBuilder mime = new StringBuilder("From: " + SENDER + "\r\nTo: " + TO + "\r\nSubject: parts\r\n"
                + "MIME-Version: 1.0\r\nContent-Type: multipart/mixed; boundary=b\r\n\r\n");
        for (int i = 0; i < parts; i++) {
            mime.append("--b\r\nContent-Type: text/plain\r\n\r\nx\r\n");
        }
        mime.append("--b--\r\n");
        return Base64.getEncoder().encodeToString(mime.toString().getBytes(StandardCharsets.US_ASCII));
    }

    private static void verifySender() {
        given()
            .contentType("application/x-www-form-urlencoded")
            .header("Authorization", SesV1Requests.AUTH)
            .formParam("Action", "VerifyEmailIdentity")
            .formParam("EmailAddress", SENDER)
        .when()
            .post("/")
        .then()
            .statusCode(200);
    }

    @Test
    void v1SendRawEmail_partsAtTheLimit_isSent() {
        verifySender();
        given()
            .contentType("application/x-www-form-urlencoded")
            .header("Authorization", SesV1Requests.AUTH)
            .formParam("Action", "SendRawEmail")
            .formParam("Source", SENDER)
            .formParam("Destinations.member.1", TO)
            .formParam("RawMessage.Data", rawWithParts(MimeMessages.MAX_PART_COUNT))
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body(containsString("<MessageId>"));
    }

    @Test
    void v1SendRawEmail_partsOverTheLimit_returnsInvalidParameterValue() {
        verifySender();
        given()
            .contentType("application/x-www-form-urlencoded")
            .header("Authorization", SesV1Requests.AUTH)
            .formParam("Action", "SendRawEmail")
            .formParam("Source", SENDER)
            .formParam("Destinations.member.1", TO)
            .formParam("RawMessage.Data", rawWithParts(MimeMessages.MAX_PART_COUNT + 1))
        .when()
            .post("/")
        .then()
            .statusCode(400)
            .body(containsString("<Code>InvalidParameterValue</Code>"))
            .body(containsString("Raw message could not be parsed."));
    }

    @Test
    void v2SendEmail_rawPartsOverTheLimit_isABadRequest() {
        verifySender();
        SesV2Requests.v2()
            .body("""
                {
                    "FromEmailAddress": "%s",
                    "Destination": {"ToAddresses": ["%s"]},
                    "Content": {"Raw": {"Data": "%s"}}
                }
                """.formatted(SENDER, TO, rawWithParts(MimeMessages.MAX_PART_COUNT + 1)))
        .when()
            .post("/v2/email/outbound-emails")
        .then()
            .statusCode(400)
            .body("__type", equalTo("BadRequestException"))
            .body("message", equalTo("Raw message could not be parsed."));
    }
}
