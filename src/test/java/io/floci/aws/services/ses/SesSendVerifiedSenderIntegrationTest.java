package io.floci.aws.services.ses;

import io.quarkus.test.junit.QuarkusTest;
import io.restassured.specification.RequestSpecification;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;

import static io.floci.aws.services.ses.SesV2Requests.v2;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.everyItem;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.notNullValue;

/**
 * The send operations require a verified sender, as on AWS: "The message must be sent from a
 * verified email address or domain. If you attempt to send email using a non-verified address or
 * domain, the operation results in an "Email address not verified" error."
 * (<a href="https://docs.aws.amazon.com/ses/latest/APIReference/API_SendEmail.html">SendEmail</a>).
 * An address counts as verified when the address itself, its domain or a parent domain is a verified
 * identity. The check covers every "From", "Source", "Sender" and "Return-Path" address
 * (<a href="https://docs.aws.amazon.com/ses/latest/dg/troubleshoot-error-messages.html">Email
 * sending errors</a>) the send uses, except the ones a sending-authorization ARN puts under another
 * account's identity.
 */
@QuarkusTest
class SesSendVerifiedSenderIntegrationTest {

    private static final String UNVERIFIED = "never-verified@unverified-sender.floci.test";
    private static final String VERIFIED = "verified@verified-sender.floci.test";
    private static final String NOT_VERIFIED_MESSAGE =
            "Email address is not verified. The following identities failed the check in region US-EAST-1: ";
    private static final String TEMPLATE = "verified-sender-check";

    // Sending authorization: the owner account verifies OWNER_ADDRESS, and the delegate account
    // sends from it.
    private static final String OWNER_ACCOUNT = "111111111111";
    private static final String DELEGATE_ACCOUNT = "222222222222";
    private static final String OWNER_ADDRESS = "user@owner.floci.test";
    private static final String OWNER_IDENTITY_ARN =
            "arn:aws:ses:us-east-1:" + OWNER_ACCOUNT + ":identity/" + OWNER_ADDRESS;
    private static final String DELEGATE_IDENTITY_ARN =
            "arn:aws:ses:us-east-1:" + DELEGATE_ACCOUNT + ":identity/" + OWNER_ADDRESS;
    private static final String DELEGATE_AUTH_V1 =
            "AWS4-HMAC-SHA256 Credential=" + DELEGATE_ACCOUNT + "/20260101/us-east-1/email/aws4_request";
    private static final String DELEGATE_AUTH_V2 =
            "AWS4-HMAC-SHA256 Credential=" + DELEGATE_ACCOUNT + "/20260101/us-east-1/ses/aws4_request";

    private static RequestSpecification sendEmail(String authorization, String source) {
        return SesV1Requests.query(authorization, "SendEmail")
                .formParam("Source", source)
                .formParam("Destination.ToAddresses.member.1", "to@example.com")
                .formParam("Message.Subject.Data", "s")
                .formParam("Message.Body.Text.Data", "b");
    }

    private static RequestSpecification sendRawEmail(String authorization, String rawMessage) {
        return SesV1Requests.query(authorization, "SendRawEmail")
                .formParam("Destinations.member.1", "to@example.com")
                .formParam("RawMessage.Data", rawMessage);
    }

    private static RequestSpecification sendTemplatedEmail(String authorization, String source) {
        return SesV1Requests.query(authorization, "SendTemplatedEmail")
                .formParam("Source", source)
                .formParam("Destination.ToAddresses.member.1", "to@example.com")
                .formParam("Template", TEMPLATE)
                .formParam("TemplateData", "{}");
    }

    private static String simpleBody(String from) {
        return """
                {
                    "FromEmailAddress": "%s",
                    "Destination": {"ToAddresses": ["to@example.com"]},
                    "Content": {"Simple": {"Subject": {"Data": "s"}, "Body": {"Text": {"Data": "b"}}}}
                }
                """.formatted(from);
    }

    private static void verifyEmailIdentity(String address) {
        SesV1Requests.query("VerifyEmailIdentity").formParam("EmailAddress", address)
            .when().post("/").then().statusCode(200);
    }

    private static void verifyOwnerAddress() {
        verifyOwnerAddress(OWNER_ADDRESS);
    }

    private static void verifyOwnerAddress(String address) {
        SesV1Requests.query("AWS4-HMAC-SHA256 Credential=" + OWNER_ACCOUNT + "/20260101/us-east-1/email/aws4_request",
                "VerifyEmailIdentity")
            .formParam("EmailAddress", address)
            .when().post("/").then().statusCode(200);
    }

    private static void createTemplate(String authorization) {
        SesV1Requests.query(authorization, "CreateTemplate")
            .formParam("Template.TemplateName", TEMPLATE)
            .formParam("Template.SubjectPart", "s")
            .formParam("Template.TextPart", "b")
        .when()
            .post("/");
    }

    /** A base64 raw message from {@code from}, with each of {@code headers} ("Name: value") above it. */
    private static String rawMessage(String from, String... headers) {
        StringBuilder raw = new StringBuilder();
        for (String header : headers) {
            raw.append(header).append("\r\n");
        }
        raw.append("From: ").append(from).append("\r\nTo: to@example.com\r\nSubject: s\r\n\r\nbody");
        return Base64.getEncoder().encodeToString(raw.toString().getBytes(StandardCharsets.UTF_8));
    }

    private static void assertSent(RequestSpecification request, String action) {
        request
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body(action + "Response." + action + "Result.MessageId", notNullValue());
    }

    private static void assertSentV2(RequestSpecification request) {
        request
        .when()
            .post("/v2/email/outbound-emails")
        .then()
            .statusCode(200)
            .body("MessageId", notNullValue());
    }

    private static void assertMessageRejectedV2(RequestSpecification request, String unverified) {
        request
        .when()
            .post("/v2/email/outbound-emails")
        .then()
            .statusCode(400)
            .body("__type", equalTo("MessageRejected"))
            .body("message", equalTo(NOT_VERIFIED_MESSAGE + unverified));
    }

    private static void assertMessageRejected(RequestSpecification request, String unverified) {
        request
        .when()
            .post("/")
        .then()
            .statusCode(400)
            .body("ErrorResponse.Error.Code", equalTo("MessageRejected"))
            .body("ErrorResponse.Error.Message", equalTo(NOT_VERIFIED_MESSAGE + unverified));
    }

    private static void assertNothingCapturedFrom(String source) {
        given()
        .when()
            .get("/_aws/ses")
        .then()
            .statusCode(200)
            .body("messages.Source", everyItem(not(equalTo(source))));
    }

    @Test
    void v1SendEmail_unverifiedSource_returnsMessageRejected() {
        assertMessageRejected(sendEmail(SesV1Requests.AUTH, UNVERIFIED), UNVERIFIED);

        assertNothingCapturedFrom(UNVERIFIED);
    }

    @Test
    void v1SendEmail_displayNameSourceWithVerifiedAddress_succeeds() {
        verifyEmailIdentity(VERIFIED);

        assertSent(sendEmail(SesV1Requests.AUTH, "Verified Sender <" + VERIFIED + ">"), "SendEmail");
    }

    /**
     * A display name may quote angle brackets, so the Source's address is its last angle-addr, as
     * {@code ses:FromAddress} and the identity the send is checked on read it.
     */
    @Test
    void v1SendEmail_displayNameQuotingBracketsBeforeAVerifiedAddress_succeeds() {
        verifyEmailIdentity(VERIFIED);

        assertSent(sendEmail(SesV1Requests.AUTH, "\"Team <" + UNVERIFIED + ">\" <" + VERIFIED + ">"), "SendEmail");
    }

    /**
     * A comment after the mailbox is no address the send is from, so a verified address in one leaves the
     * mailbox's own to be verified.
     */
    @Test
    void v1SendEmail_verifiedAddressInACommentAfterAnUnverifiedMailbox_returnsMessageRejected() {
        verifyEmailIdentity(VERIFIED);

        assertMessageRejected(sendEmail(SesV1Requests.AUTH, "Sender <" + UNVERIFIED + "> (note <" + VERIFIED + ">)"),
                UNVERIFIED);
        assertNothingCapturedFrom(UNVERIFIED);
    }

    /** The null reverse-path a bounce is sent with names no address, so there is none to verify. */
    @Test
    void v1SendRawEmail_nullReturnPath_succeeds() {
        verifyEmailIdentity(VERIFIED);

        assertSent(sendRawEmail(SesV1Requests.AUTH, rawMessage(VERIFIED, "Return-Path: <>")), "SendRawEmail");
    }

    @Test
    void v1SendRawEmail_unverifiedSource_returnsMessageRejected() {
        assertMessageRejected(sendRawEmail(SesV1Requests.AUTH, rawMessage(UNVERIFIED)).formParam("Source", UNVERIFIED),
                UNVERIFIED);

        assertNothingCapturedFrom(UNVERIFIED);
    }

    @Test
    void v1SendRawEmail_withoutSource_unverifiedMimeFrom_returnsMessageRejected() {
        assertMessageRejected(sendRawEmail(SesV1Requests.AUTH, rawMessage(UNVERIFIED)), UNVERIFIED);
    }

    @Test
    void v1SendTemplatedEmail_unverifiedSource_returnsMessageRejected() {
        createTemplate(SesV1Requests.AUTH);

        assertMessageRejected(sendTemplatedEmail(SesV1Requests.AUTH, UNVERIFIED), UNVERIFIED);
    }

    @Test
    void v2SendEmail_simple_unverifiedFrom_returnsMessageRejected() {
        assertMessageRejectedV2(v2(SesV2Requests.AUTH).body(simpleBody(UNVERIFIED)), UNVERIFIED);

        assertNothingCapturedFrom(UNVERIFIED);
    }

    @Test
    void v2SendEmail_raw_unverifiedMimeFrom_returnsMessageRejected() {
        assertMessageRejectedV2(v2(SesV2Requests.AUTH).body("""
                {
                    "Destination": {"ToAddresses": ["to@example.com"]},
                    "Content": {"Raw": {"Data": "%s"}}
                }
                """.formatted(rawMessage(UNVERIFIED))), UNVERIFIED);
    }

    @Test
    void v2SendEmail_verifiedEmailIdentity_succeeds() {
        v2(SesV2Requests.AUTH).body("{\"EmailIdentity\": \"v2-" + VERIFIED + "\"}")
        .when()
            .post("/v2/email/identities");

        assertSentV2(v2(SesV2Requests.AUTH).body(simpleBody("v2-" + VERIFIED)));
    }

    @Test
    void v2SendEmail_addressUnderVerifiedDomain_succeeds() {
        String domain = "verified-domain.floci.test";
        SesDomainIdentityTestHelper.createVerified(domain, SesV2Requests.AUTH);

        assertSentV2(v2(SesV2Requests.AUTH).body(simpleBody("anyone@" + domain)));
    }

    @Test
    void v2SendEmail_addressUnderASubdomainOfAVerifiedDomain_succeeds() {
        // "if you create and verify an identity for example.com, you don't need to create separate
        // identities for a.example.com, a.b.example.com, user@example.com, user@a.example.com".
        String domain = "verified-parent.floci.test";
        SesDomainIdentityTestHelper.createVerified(domain, SesV2Requests.AUTH);

        assertSentV2(v2(SesV2Requests.AUTH).body(simpleBody("anyone@a.b." + domain)));
    }

    @Test
    void v1SendEmail_addressUnderADomainThatOnlyEndsLikeAVerifiedOne_returnsMessageRejected() {
        String domain = "verified-suffix.floci.test";
        SesDomainIdentityTestHelper.createVerified(domain, SesV2Requests.AUTH);
        String lookalike = "anyone@not-" + domain;

        assertMessageRejected(sendEmail(SesV1Requests.AUTH, lookalike), lookalike);
    }

    @Test
    void v1SendRawEmail_withoutSource_unverifiedSecondMimeFrom_returnsMessageRejected() {
        String first = "first-" + VERIFIED;
        String second = "second@unverified-sender.floci.test";
        verifyEmailIdentity(first);

        assertMessageRejected(sendRawEmail(SesV1Requests.AUTH, rawMessage(first + ", " + second)), second);

        assertNothingCapturedFrom(first);
    }

    @Test
    void v1SendRawEmail_withoutSource_everyMimeFromVerified_succeeds() {
        String first = "both-first-" + VERIFIED;
        String second = "both-second-" + VERIFIED;
        verifyEmailIdentity(first);
        verifyEmailIdentity(second);

        assertSent(sendRawEmail(SesV1Requests.AUTH, rawMessage(first + ", " + second)), "SendRawEmail");
    }

    @Test
    void v1SendEmail_addressUnderPendingDomain_returnsMessageRejected() {
        // A domain identity stays Pending until its DKIM records are published, and a pending
        // domain does not verify the addresses under it.
        String domain = "pending-domain.floci.test";
        SesV1Requests.query("VerifyDomainIdentity").formParam("Domain", domain)
            .when().post("/").then().statusCode(200);

        assertMessageRejected(sendEmail(SesV1Requests.AUTH, "anyone@" + domain), "anyone@" + domain);
    }

    @Test
    void v1SendEmail_unverifiedReturnPath_returnsMessageRejected() {
        String source = "rp-source-" + VERIFIED;
        String returnPath = "bounces@unverified-sender.floci.test";
        verifyEmailIdentity(source);

        assertMessageRejected(sendEmail(SesV1Requests.AUTH, source).formParam("ReturnPath", returnPath), returnPath);

        assertNothingCapturedFrom(source);
    }

    @Test
    void v1SendTemplatedEmail_unverifiedReturnPath_returnsMessageRejected() {
        String source = "rp-templated-" + VERIFIED;
        String returnPath = "templated-bounces@unverified-sender.floci.test";
        verifyEmailIdentity(source);
        createTemplate(SesV1Requests.AUTH);

        assertMessageRejected(sendTemplatedEmail(SesV1Requests.AUTH, source).formParam("ReturnPath", returnPath), returnPath);

        assertNothingCapturedFrom(source);
    }

    @Test
    void v2SendEmail_simple_unverifiedFeedbackForwardingAddress_returnsMessageRejected() {
        String source = "rp-v2-" + VERIFIED;
        String feedback = "v2-bounces@unverified-sender.floci.test";
        verifyEmailIdentity(source);

        assertMessageRejectedV2(v2(SesV2Requests.AUTH).body("""
                {
                    "FromEmailAddress": "%s",
                    "FeedbackForwardingEmailAddress": "%s",
                    "Destination": {"ToAddresses": ["to@example.com"]},
                    "Content": {"Simple": {"Subject": {"Data": "s"}, "Body": {"Text": {"Data": "b"}}}}
                }
                """.formatted(source, feedback)), feedback);

        assertNothingCapturedFrom(source);
    }

    @Test
    void v2SendEmail_raw_unverifiedFeedbackForwardingAddress_returnsMessageRejected() {
        String source = "rp-v2-raw-" + VERIFIED;
        String feedback = "v2-raw-bounces@unverified-sender.floci.test";
        verifyEmailIdentity(source);

        assertMessageRejectedV2(v2(SesV2Requests.AUTH).body("""
                {
                    "FeedbackForwardingEmailAddress": "%s",
                    "Destination": {"ToAddresses": ["to@example.com"]},
                    "Content": {"Raw": {"Data": "%s"}}
                }
                """.formatted(feedback, rawMessage(source))), feedback);

        assertNothingCapturedFrom(source);
    }

    @Test
    void v1SendRawEmail_verifiedSourceWithUnverifiedMimeFrom_returnsMessageRejected() {
        String source = "raw-source-" + VERIFIED;
        verifyEmailIdentity(source);

        assertMessageRejected(sendRawEmail(SesV1Requests.AUTH, rawMessage(UNVERIFIED)).formParam("Source", source), UNVERIFIED);

        assertNothingCapturedFrom(source);
    }

    @Test
    void v2SendEmail_raw_verifiedFromEmailAddress_mimeFromIsNotChecked() {
        // A v2 raw send reads the From header only in place of a missing FromEmailAddress.
        String source = "raw-v2-source-" + VERIFIED;
        verifyEmailIdentity(source);

        assertSentV2(v2(SesV2Requests.AUTH).body("""
                {
                    "FromEmailAddress": "%s",
                    "Destination": {"ToAddresses": ["to@example.com"]},
                    "Content": {"Raw": {"Data": "%s"}}
                }
                """.formatted(source, rawMessage(UNVERIFIED))));
    }

    @Test
    void v1SendRawEmail_unverifiedSenderHeader_returnsMessageRejected() {
        String from = "raw-sender-from-" + VERIFIED;
        String sender = "assistant@unverified-sender.floci.test";
        verifyEmailIdentity(from);

        assertMessageRejected(sendRawEmail(SesV1Requests.AUTH, rawMessage(from, "Sender: " + sender)), sender);

        assertNothingCapturedFrom(from);
    }

    @Test
    void v1SendRawEmail_unverifiedReturnPathHeader_returnsMessageRejected() {
        String from = "raw-return-path-from-" + VERIFIED;
        String returnPath = "raw-bounces@unverified-sender.floci.test";
        verifyEmailIdentity(from);

        assertMessageRejected(sendRawEmail(SesV1Requests.AUTH, rawMessage(from, "Return-Path: <" + returnPath + ">")),
                returnPath);

        assertNothingCapturedFrom(from);
    }

    @Test
    void v1SendRawEmail_sourceFromSenderAndReturnPathAllVerified_succeeds() {
        String source = "all-source-" + VERIFIED;
        String from = "all-from-" + VERIFIED;
        String sender = "all-sender-" + VERIFIED;
        String returnPath = "all-return-path-" + VERIFIED;
        for (String address : List.of(source, from, sender, returnPath)) {
            verifyEmailIdentity(address);
        }

        assertSent(sendRawEmail(SesV1Requests.AUTH, rawMessage(from, "Sender: " + sender, "Return-Path: <" + returnPath + ">"))
                .formParam("Source", source), "SendRawEmail");
    }

    @Test
    void v1SendEmail_twoUnverifiedAddresses_oneErrorNamesBoth() {
        String returnPath = "both-bounces@unverified-sender.floci.test";

        assertMessageRejected(sendEmail(SesV1Requests.AUTH, UNVERIFIED).formParam("ReturnPath", returnPath),
                UNVERIFIED + ", " + returnPath);
    }

    @Test
    void v1SendEmail_sourceArnOfAnotherAccount_succeeds() {
        verifyOwnerAddress();

        assertSent(sendEmail(DELEGATE_AUTH_V1, OWNER_ADDRESS).formParam("SourceArn", OWNER_IDENTITY_ARN),
                "SendEmail");
    }

    @Test
    void v1SendEmail_addressVerifiedOnlyInAnotherAccount_withoutSourceArn_returnsMessageRejected() {
        verifyOwnerAddress();

        assertMessageRejected(sendEmail(DELEGATE_AUTH_V1, OWNER_ADDRESS), OWNER_ADDRESS);
    }

    /**
     * An identity ARN of the caller's own account is checked as the identity it names there, which the delegate never
     * verified, and the refusal names the ARN, as AWS's does ("The following identities failed the check in region
     * US-WEST-2: arn:aws:ses:...:identity/example.com", wire capture).
     */
    @Test
    void v1SendEmail_sourceArnOfTheCallersOwnAccount_returnsMessageRejectedNamingTheArn() {
        verifyOwnerAddress();

        assertMessageRejected(sendEmail(DELEGATE_AUTH_V1, OWNER_ADDRESS)
            .formParam("SourceArn", DELEGATE_IDENTITY_ARN), DELEGATE_IDENTITY_ARN);
    }

    /**
     * The delegate sender "must send the emails from the AWS Region in which the identity owner's identity is
     * verified" (developer guide, sending authorization): an identity of another account its owner never verified
     * refuses the send, named by its ARN.
     */
    @Test
    void v1SendEmail_sourceArnOfAnotherAccountsUnverifiedIdentity_returnsMessageRejectedNamingTheArn() {
        String address = "pending@owner-unverified.floci.test";
        String arn = "arn:aws:ses:us-east-1:" + OWNER_ACCOUNT + ":identity/" + address;

        assertMessageRejected(sendEmail(DELEGATE_AUTH_V1, address).formParam("SourceArn", arn), arn);
    }

    /**
     * A nominated identity is checked itself: a domain of the caller's own account it never verified refuses the send,
     * though the address in it is verified, and the refusal names the domain's ARN (wire capture of v1 SendEmail).
     */
    @Test
    void v1SendEmail_sourceArnOfAnUnverifiedDomain_returnsMessageRejectedThoughTheAddressIsVerified() {
        String address = "self@own-nominated.floci.test";
        String arn = "arn:aws:ses:us-east-1:000000000000:identity/own-nominated.floci.test";
        verifyEmailIdentity(address);

        assertMessageRejected(sendEmail(SesV1Requests.AUTH, address).formParam("SourceArn", arn), arn);
        assertSent(sendEmail(SesV1Requests.AUTH, address), "SendEmail");
    }

    @Test
    void v1SendEmail_sourceArnThatNamesNoSesIdentity_isRefusedAsTheFromArn() {
        verifyOwnerAddress();

        for (String arn : List.of("arn:aws:ses:us-east-1:" + OWNER_ACCOUNT + ":configuration-set/owner",
                "arn:aws:sns:us-east-1:" + OWNER_ACCOUNT + ":identity/" + OWNER_ADDRESS, "not-an-identity-arn",
                "arn:aws:ses:us-west-2:" + OWNER_ACCOUNT + ":identity/" + OWNER_ADDRESS)) {
            assertInvalidParameter(sendEmail(DELEGATE_AUTH_V1, OWNER_ADDRESS).formParam("SourceArn", arn),
                    "The From ARN <" + arn + "> is not a valid SES identity.");
        }
    }

    @Test
    void v1SendEmail_returnPathArnThatNamesNoSesIdentity_isRefusedWithoutAReturnPath() {
        assertInvalidParameter(sendEmail(SesV1Requests.AUTH, VERIFIED)
            .formParam("ReturnPathArn", "not-an-identity-arn"),
                "The Return Path ARN <not-an-identity-arn> is not a valid SES identity.");
    }

    @Test
    void v1SendEmail_sourceArnOfADomainOutsideTheSource_doesNotAlign() {
        String arn = "arn:aws:ses:us-east-1:" + OWNER_ACCOUNT + ":identity/user.owner.floci.test";

        assertInvalidParameter(sendEmail(DELEGATE_AUTH_V1, "Owner <" + OWNER_ADDRESS + ">").formParam("SourceArn", arn),
                "The address '" + OWNER_ADDRESS + "' does not align with the given ARN '" + arn + "'.");
        assertInvalidParameter(sendTemplatedEmail(DELEGATE_AUTH_V1, VERIFIED)
            .formParam("ReturnPath", OWNER_ADDRESS)
            .formParam("ReturnPathArn", arn),
                "The address '" + OWNER_ADDRESS + "' does not align with the given ARN '" + arn + "'.");
    }

    /**
     * The ARN of the Source's domain or a parent of it aligns, so the send reaches the check of that identity, which
     * the owner never verified, rather than the refusal of an ARN that does not align.
     */
    @Test
    void v1SendEmail_sourceArnOfTheSourcesDomainOrAParentOfIt_aligns() {
        verifyOwnerAddress();

        for (String domain : List.of("owner.floci.test", "OWNER.Floci.test", "floci.test")) {
            String arn = "arn:aws:ses:us-east-1:" + OWNER_ACCOUNT + ":identity/" + domain;
            assertMessageRejected(sendEmail(DELEGATE_AUTH_V1, OWNER_ADDRESS).formParam("SourceArn", arn), arn);
        }
    }

    /** The domain of a mailbox whose quoted local part holds an {@code @} is what follows its last one. */
    @Test
    void v1SendEmail_sourceArnOfTheDomainOfAQuotedLocalPartHoldingAnAt_aligns() {
        String quoted = "\"a@b\"@owner.floci.test";
        String arn = "arn:aws:ses:us-east-1:" + OWNER_ACCOUNT + ":identity/owner.floci.test";
        verifyOwnerAddress(quoted);

        assertMessageRejected(sendEmail(DELEGATE_AUTH_V1, quoted).formParam("SourceArn", arn), arn);
    }

    @Test
    void v1SendRawEmail_arnsThatNameNoSesIdentity_areRefusedAsTheirMembers() {
        assertInvalidParameter(sendRawEmail(SesV1Requests.AUTH, rawMessage(VERIFIED))
            .formParam("FromArn", "not-an-identity-arn"),
                "The From ARN <not-an-identity-arn> is not a valid SES identity.");
        assertInvalidParameter(sendRawEmail(SesV1Requests.AUTH, rawMessage(VERIFIED))
            .formParam("Source", VERIFIED)
            .formParam("SourceArn", "not-an-identity-arn"),
                "The Source ARN <not-an-identity-arn> is not a valid SES identity.");
        assertInvalidParameter(sendRawEmail(SesV1Requests.AUTH, rawMessage(VERIFIED,
                "X-SES-RETURN-PATH-ARN: not-an-identity-arn")),
                "The Return Path ARN <not-an-identity-arn> is not a valid SES identity.");
    }

    @Test
    void v1SendRawEmail_fromArnHeaderOutsideTheFromLine_doesNotAlign() {
        String arn = "arn:aws:ses:us-east-1:" + OWNER_ACCOUNT + ":identity/other.floci.test";

        assertInvalidParameter(sendRawEmail(DELEGATE_AUTH_V1, rawMessage(OWNER_ADDRESS, "X-SES-FROM-ARN: " + arn)),
                "The address '" + OWNER_ADDRESS + "' does not align with the given ARN '" + arn + "'.");
    }

    @Test
    void v1SendBulkTemplatedEmail_sourceArnThatNamesNoSesIdentity_isRefusedAsTheFromArn() {
        createTemplate(SesV1Requests.AUTH);

        assertInvalidParameter(sendBulkTemplatedEmail(SesV1Requests.AUTH, VERIFIED)
            .formParam("SourceArn", "not-an-identity-arn"),
                "The From ARN <not-an-identity-arn> is not a valid SES identity.");
    }

    @Test
    void v2SendEmail_identityArnsThatNameNoSesIdentityOrDoNotAlign_areRefused() {
        String misaligned = "arn:aws:ses:us-east-1:" + OWNER_ACCOUNT + ":identity/absent.floci.test";

        assertBadRequestV2(v2(DELEGATE_AUTH_V2).body(simpleBody(OWNER_ADDRESS).replace("\"FromEmailAddress\"",
                "\"FromEmailAddressIdentityArn\": \"" + OWNER_ADDRESS + "\", \"FromEmailAddress\"")),
                "The From ARN <" + OWNER_ADDRESS + "> is not a valid SES identity.");
        assertBadRequestV2(v2(DELEGATE_AUTH_V2).body(simpleBody(OWNER_ADDRESS).replace("\"FromEmailAddress\"",
                "\"FromEmailAddressIdentityArn\": \"" + misaligned + "\", \"FromEmailAddress\"")),
                "The address '" + OWNER_ADDRESS + "' does not align with the given ARN '" + misaligned + "'.");
        assertBadRequestV2(v2(DELEGATE_AUTH_V2).body(simpleBody(OWNER_ADDRESS).replace("\"FromEmailAddress\"",
                "\"FeedbackForwardingEmailAddress\": \"bounces@owner.floci.test\", "
                        + "\"FeedbackForwardingEmailAddressIdentityArn\": \"absent.floci.test\", "
                        + "\"FromEmailAddress\"")),
                "The Return Path ARN <absent.floci.test> is not a valid SES identity.");
    }

    @Test
    void v2SendEmail_raw_arnHeadersThatNameNoSesIdentity_areRefusedAsTheirHeaders() {
        String from = "raw-arn-headers@unverified-sender.floci.test";

        assertBadRequestV2(v2(SesV2Requests.AUTH).body(rawBody(from,
                rawMessage("raw-header@unverified-sender.floci.test", "X-SES-FROM-ARN: not-an-arn-header"))),
                "The From ARN <not-an-arn-header> is not a valid SES identity.");
        assertBadRequestV2(v2(SesV2Requests.AUTH).body(rawBody(from,
                rawMessage("raw-header@unverified-sender.floci.test", "X-SES-SOURCE-ARN: not-an-arn-header"))),
                "The Source ARN <not-an-arn-header> is not a valid SES identity.");
        // v2 reads no X-SES-RETURN-PATH-ARN, and FromEmailAddressIdentityArn stands for the two others: neither
        // header is weighed, and the send reaches the sender check.
        assertMessageRejectedV2(v2(SesV2Requests.AUTH).body(rawBody(from,
                rawMessage("raw-header@unverified-sender.floci.test", "X-SES-RETURN-PATH-ARN: not-an-arn-header"))),
                from);
        String fromArn = "arn:aws:ses:us-east-1:000000000000:identity/" + from;
        String overriding = rawBody(from, rawMessage("raw-header@unverified-sender.floci.test",
                "X-SES-FROM-ARN: not-an-arn-header")).replace("\"FromEmailAddress\"",
                "\"FromEmailAddressIdentityArn\": \"" + fromArn + "\", \"FromEmailAddress\"");
        assertMessageRejectedV2(v2(SesV2Requests.AUTH).body(overriding), fromArn);
    }

    @Test
    void v2SendBulkEmail_fromIdentityArnThatNamesNoSesIdentity_isRefused() {
        v2(SesV2Requests.AUTH).body(bulkBody(VERIFIED, "\"FromEmailAddressIdentityArn\": \"not-an-identity-arn\",",
                "[{\"Destination\": {\"ToAddresses\": [\"to@example.com\"]}}]"))
        .when()
            .post("/v2/email/outbound-bulk-emails")
        .then()
            .statusCode(400)
            .body("__type", equalTo("BadRequestException"))
            .body("message", equalTo("The From ARN <not-an-identity-arn> is not a valid SES identity."));
    }

    private static String rawBody(String from, String rawMessage) {
        return """
                {
                    "FromEmailAddress": "%s",
                    "Destination": {"ToAddresses": ["to@example.com"]},
                    "Content": {"Raw": {"Data": "%s"}}
                }
                """.formatted(from, rawMessage);
    }

    private static void assertInvalidParameter(RequestSpecification request, String message) {
        request
        .when()
            .post("/")
        .then()
            .statusCode(400)
            .body("ErrorResponse.Error.Code", equalTo("InvalidParameterValue"))
            .body("ErrorResponse.Error.Message", equalTo(message));
    }

    private static void assertBadRequestV2(RequestSpecification request, String message) {
        request
        .when()
            .post("/v2/email/outbound-emails")
        .then()
            .statusCode(400)
            .body("__type", equalTo("BadRequestException"))
            .body("message", equalTo(message));
    }

    @Test
    void v1SendEmail_returnPathArnOfAnotherAccount_coversOnlyTheReturnPath() {
        verifyOwnerAddress();

        assertMessageRejected(sendEmail(DELEGATE_AUTH_V1, UNVERIFIED)
            .formParam("ReturnPath", OWNER_ADDRESS)
            .formParam("ReturnPathArn", OWNER_IDENTITY_ARN), UNVERIFIED);
    }

    @Test
    void v1SendTemplatedEmail_sourceAndReturnPathArnsOfAnotherAccount_succeeds() {
        verifyOwnerAddress();
        createTemplate(DELEGATE_AUTH_V1);

        assertSent(sendTemplatedEmail(DELEGATE_AUTH_V1, OWNER_ADDRESS)
            .formParam("SourceArn", OWNER_IDENTITY_ARN)
            .formParam("ReturnPath", OWNER_ADDRESS)
            .formParam("ReturnPathArn", OWNER_IDENTITY_ARN), "SendTemplatedEmail");
    }

    @Test
    void v1SendRawEmail_sourceArnHeaderOfAnotherAccount_coversTheFromAndReturnPath() {
        verifyOwnerAddress();

        assertSent(sendRawEmail(DELEGATE_AUTH_V1, rawMessage(OWNER_ADDRESS,
                "X-SES-SOURCE-ARN: " + OWNER_IDENTITY_ARN, "Return-Path: <" + OWNER_ADDRESS + ">")), "SendRawEmail");
    }

    @Test
    void v1SendRawEmail_sourceArnOfAnotherAccount_leavesAFromLineItDoesNotCoverToBeVerified() {
        verifyOwnerAddress();

        assertMessageRejected(sendRawEmail(DELEGATE_AUTH_V1, rawMessage(UNVERIFIED))
            .formParam("Source", OWNER_ADDRESS)
            .formParam("SourceArn", OWNER_IDENTITY_ARN), UNVERIFIED);
    }

    @Test
    void v1SendRawEmail_sourceArnOfAnotherAccount_leavesAReturnPathItDoesNotCoverToBeVerified() {
        verifyOwnerAddress();

        assertMessageRejected(sendRawEmail(DELEGATE_AUTH_V1, rawMessage(OWNER_ADDRESS,
                "X-SES-SOURCE-ARN: " + OWNER_IDENTITY_ARN, "Return-Path: <" + UNVERIFIED + ">")), UNVERIFIED);
    }

    @Test
    void v1SendRawEmail_fromArnOfAnotherAccount_leavesAFromMailboxItDoesNotCoverToBeVerified() {
        verifyOwnerAddress();

        assertMessageRejected(sendRawEmail(DELEGATE_AUTH_V1, rawMessage(OWNER_ADDRESS + ", " + UNVERIFIED,
                "X-SES-FROM-ARN: " + OWNER_IDENTITY_ARN)), UNVERIFIED);
    }

    @Test
    void v1SendRawEmail_fromAndReturnPathArnHeadersOfAnotherAccount_coverTheirAddresses() {
        verifyOwnerAddress();

        assertSent(sendRawEmail(DELEGATE_AUTH_V1, rawMessage(OWNER_ADDRESS,
                "X-SES-FROM-ARN: " + OWNER_IDENTITY_ARN, "X-SES-RETURN-PATH-ARN: " + OWNER_IDENTITY_ARN,
                "Return-Path: <" + OWNER_ADDRESS + ">")), "SendRawEmail");
    }

    @Test
    void v1SendRawEmail_sourceArnParameterWinsOverItsHeader() {
        verifyOwnerAddress();

        assertSent(sendRawEmail(DELEGATE_AUTH_V1,
                rawMessage(OWNER_ADDRESS, "X-SES-SOURCE-ARN: " + DELEGATE_IDENTITY_ARN))
            .formParam("Source", OWNER_ADDRESS)
            .formParam("SourceArn", OWNER_IDENTITY_ARN), "SendRawEmail");
    }

    @Test
    void v1SendRawEmail_fromArnParameterWinsOverItsHeader() {
        verifyOwnerAddress();

        assertSent(sendRawEmail(DELEGATE_AUTH_V1, rawMessage(OWNER_ADDRESS, "X-SES-FROM-ARN: " + DELEGATE_IDENTITY_ARN))
            .formParam("FromArn", OWNER_IDENTITY_ARN), "SendRawEmail");
    }

    @Test
    void v1SendRawEmail_returnPathArnParameterCoversTheReturnPathHeader() {
        verifyOwnerAddress();

        assertSent(sendRawEmail(DELEGATE_AUTH_V1, rawMessage(OWNER_ADDRESS, "Return-Path: <" + OWNER_ADDRESS + ">"))
            .formParam("FromArn", OWNER_IDENTITY_ARN)
            .formParam("ReturnPathArn", OWNER_IDENTITY_ARN), "SendRawEmail");
    }

    @Test
    void v2SendEmail_fromAndFeedbackForwardingIdentityArnsOfAnotherAccount_succeeds() {
        verifyOwnerAddress();

        assertSentV2(v2(DELEGATE_AUTH_V2).body("""
                {
                    "FromEmailAddress": "%s",
                    "FromEmailAddressIdentityArn": "%s",
                    "FeedbackForwardingEmailAddress": "%s",
                    "FeedbackForwardingEmailAddressIdentityArn": "%s",
                    "Destination": {"ToAddresses": ["to@example.com"]},
                    "Content": {"Simple": {"Subject": {"Data": "s"}, "Body": {"Text": {"Data": "b"}}}}
                }
                """.formatted(OWNER_ADDRESS, OWNER_IDENTITY_ARN, OWNER_ADDRESS, OWNER_IDENTITY_ARN)));
    }

    /** v2 checks a nominated identity of another account in that account too, and names its ARN. */
    @Test
    void v2SendEmail_fromIdentityArnOfAnotherAccountsUnverifiedIdentity_returnsMessageRejectedNamingTheArn() {
        String address = "pending-v2@owner-unverified.floci.test";
        String arn = "arn:aws:ses:us-east-1:" + OWNER_ACCOUNT + ":identity/" + address;

        assertMessageRejectedV2(v2(DELEGATE_AUTH_V2).body(simpleBody(address).replace("\"FromEmailAddress\"",
                "\"FromEmailAddressIdentityArn\": \"" + arn + "\", \"FromEmailAddress\"")), arn);
    }

    @Test
    void v2SendEmail_raw_fromEmailAddressIdentityArnOverridesTheArnHeaders() {
        // "For Raw emails, the FromEmailAddressIdentityArn value overrides the X-SES-SOURCE-ARN and
        // X-SES-FROM-ARN headers specified in raw email message content."
        verifyOwnerAddress();

        assertSentV2(v2(DELEGATE_AUTH_V2).body("""
                {
                    "FromEmailAddressIdentityArn": "%s",
                    "Destination": {"ToAddresses": ["to@example.com"]},
                    "Content": {"Raw": {"Data": "%s"}}
                }
                """.formatted(OWNER_IDENTITY_ARN, rawMessage(OWNER_ADDRESS,
                        "X-SES-SOURCE-ARN: " + DELEGATE_IDENTITY_ARN, "X-SES-FROM-ARN: " + DELEGATE_IDENTITY_ARN))));
    }

    @Test
    void v2SendEmail_raw_returnPathArnHeaderNamesNoIdentity() {
        // v2 names X-SES-SOURCE-ARN and X-SES-FROM-ARN alone for raw content, so the return path
        // stays the sender's own and has to be verified in its account.
        String from = "rp-arn-header-v2@delegate.floci.test";
        SesV1Requests.query(DELEGATE_AUTH_V1, "VerifyEmailIdentity").formParam("EmailAddress", from)
            .when().post("/").then().statusCode(200);
        verifyOwnerAddress();

        assertMessageRejectedV2(v2(DELEGATE_AUTH_V2).body("""
                {
                    "Destination": {"ToAddresses": ["to@example.com"]},
                    "Content": {"Raw": {"Data": "%s"}}
                }
                """.formatted(rawMessage(from, "X-SES-RETURN-PATH-ARN: " + OWNER_IDENTITY_ARN,
                        "Return-Path: <" + OWNER_ADDRESS + ">"))), OWNER_ADDRESS);
    }

    private static RequestSpecification sendBulkTemplatedEmail(String authorization, String source) {
        return SesV1Requests.query(authorization, "SendBulkTemplatedEmail")
                .formParam("Source", source)
                .formParam("Template", TEMPLATE)
                .formParam("DefaultTemplateData", "{}")
                .formParam("Destinations.member.1.Destination.ToAddresses.member.1", "to@example.com");
    }

    private static String bulkBody(String from, String extraMembers, String entries) {
        return """
                {
                    "FromEmailAddress": "%s",
                    %s
                    "DefaultContent": {"Template": {"TemplateContent": {"Subject": "s", "Text": "b"},
                                                    "TemplateData": "{}"}},
                    "BulkEmailEntries": %s
                }
                """.formatted(from, extraMembers, entries);
    }

    private static String bulkBody(String from) {
        return bulkBody(from, "", "[{\"Destination\": {\"ToAddresses\": [\"to@example.com\"]}}]");
    }

    private static void assertBulkMessageRejectedV2(RequestSpecification request, String unverified) {
        request
        .when()
            .post("/v2/email/outbound-bulk-emails")
        .then()
            .statusCode(400)
            .body("__type", equalTo("MessageRejected"))
            .body("message", equalTo(NOT_VERIFIED_MESSAGE + unverified));
    }

    @Test
    void v2SendBulkEmail_unverifiedFrom_rejectsTheWholeCall() {
        assertBulkMessageRejectedV2(v2(SesV2Requests.AUTH).body(bulkBody(UNVERIFIED)), UNVERIFIED);

        assertNothingCapturedFrom(UNVERIFIED);
    }

    @Test
    void v2SendBulkEmail_unverifiedFeedbackForwardingAddress_rejectsTheWholeCall() {
        String source = "bulk-rp-" + VERIFIED;
        String feedback = "bulk-bounces@unverified-sender.floci.test";
        verifyEmailIdentity(source);

        assertBulkMessageRejectedV2(v2(SesV2Requests.AUTH).body(bulkBody(source,
                "\"FeedbackForwardingEmailAddress\": \"" + feedback + "\",",
                "[{\"Destination\": {\"ToAddresses\": [\"to@example.com\"]}}]")), feedback);

        assertNothingCapturedFrom(source);
    }

    @Test
    void v2SendBulkEmail_noEntryHasARecipient_senderIsNotChecked() {
        // AWS fails each entry on its missing destination and never reaches the sender check.
        v2(SesV2Requests.AUTH).body(bulkBody(UNVERIFIED, "", "[{\"Destination\": {}}]"))
        .when()
            .post("/v2/email/outbound-bulk-emails")
        .then()
            .statusCode(200)
            .body("BulkEmailEntryResults[0].Status", equalTo("INVALID_PARAMETER"));
    }

    @Test
    void v2SendBulkEmail_verifiedFrom_succeeds() {
        String source = "bulk-" + VERIFIED;
        verifyEmailIdentity(source);

        v2(SesV2Requests.AUTH).body(bulkBody(source))
        .when()
            .post("/v2/email/outbound-bulk-emails")
        .then()
            .statusCode(200)
            .body("BulkEmailEntryResults[0].Status", equalTo("SUCCESS"));
    }

    @Test
    void v2SendBulkEmail_fromAndFeedbackForwardingIdentityArnsOfAnotherAccount_succeeds() {
        verifyOwnerAddress();

        v2(DELEGATE_AUTH_V2).body(bulkBody(OWNER_ADDRESS,
                "\"FromEmailAddressIdentityArn\": \"" + OWNER_IDENTITY_ARN + "\","
                        + "\"FeedbackForwardingEmailAddress\": \"" + OWNER_ADDRESS + "\","
                        + "\"FeedbackForwardingEmailAddressIdentityArn\": \"" + OWNER_IDENTITY_ARN + "\",",
                "[{\"Destination\": {\"ToAddresses\": [\"to@example.com\"]}}]"))
        .when()
            .post("/v2/email/outbound-bulk-emails")
        .then()
            .statusCode(200)
            .body("BulkEmailEntryResults[0].Status", equalTo("SUCCESS"));
    }

    @Test
    void v1SendBulkTemplatedEmail_unverifiedSource_returnsMessageRejected() {
        createTemplate(SesV1Requests.AUTH);

        assertMessageRejected(sendBulkTemplatedEmail(SesV1Requests.AUTH, UNVERIFIED), UNVERIFIED);

        assertNothingCapturedFrom(UNVERIFIED);
    }

    @Test
    void v1SendBulkTemplatedEmail_sourceAndReturnPathArnsOfAnotherAccount_succeeds() {
        verifyOwnerAddress();
        createTemplate(DELEGATE_AUTH_V1);

        sendBulkTemplatedEmail(DELEGATE_AUTH_V1, OWNER_ADDRESS)
            .formParam("SourceArn", OWNER_IDENTITY_ARN)
            .formParam("ReturnPath", OWNER_ADDRESS)
            .formParam("ReturnPathArn", OWNER_IDENTITY_ARN)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("SendBulkTemplatedEmailResponse.SendBulkTemplatedEmailResult.Status.member[0].Status",
                    equalTo("Success"));
    }
}
