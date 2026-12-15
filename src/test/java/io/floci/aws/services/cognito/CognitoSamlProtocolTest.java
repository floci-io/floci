package io.floci.aws.services.cognito;

import io.floci.aws.core.common.AwsException;
import org.junit.jupiter.api.Test;
import org.w3c.dom.Element;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Base64;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CognitoSamlProtocolTest {

    private static final String POOL_ID = "us-east-1_saml";
    private static final String ACS = "https://auth.example.com/saml2/idpresponse";
    private static final String REQUEST_ID = "_request-state";
    private static final SamlTestIdentityProvider IDP = new SamlTestIdentityProvider();

    private static CognitoSamlProtocol.Metadata metadata() {
        return CognitoSamlProtocol.metadata(Map.of("MetadataFile", IDP.metadata()), "samlidp");
    }

    private static SamlTestIdentityProvider.ResponseSpec spec() {
        return new SamlTestIdentityProvider.ResponseSpec(POOL_ID, REQUEST_ID, ACS);
    }

    private static CognitoSamlProtocol.Assertion verify(SamlTestIdentityProvider.ResponseSpec spec) {
        return CognitoSamlProtocol.verify(IDP.response(spec), metadata(), POOL_ID, REQUEST_ID, ACS, spec.now);
    }

    private static void assertRefused(String reason, SamlTestIdentityProvider.ResponseSpec spec) {
        AwsException error = assertThrows(AwsException.class, () -> verify(spec));
        assertEquals("InvalidParameterException", error.getErrorCode());
        assertEquals(CognitoSamlProtocol.INVALID_RESPONSE + ": " + reason, error.getMessage());
    }

    @Test
    void metadataGivesEntityIdRedirectSignOnUrlAndSigningCertificate() {
        CognitoSamlProtocol.Metadata metadata = metadata();
        assertEquals(SamlTestIdentityProvider.ENTITY_ID, metadata.entityId());
        assertEquals(SamlTestIdentityProvider.SSO_URL, metadata.singleSignOnUrl());
        assertEquals(1, metadata.signingCertificates().size());
    }

    @Test
    void metadataIsRequiredAndMustBeReadable() {
        AwsException missing = assertThrows(AwsException.class,
                () -> CognitoSamlProtocol.metadata(Map.of(), "samlidp"));
        assertEquals("Identity provider samlidp does not have a MetadataFile configured", missing.getMessage());
        AwsException unreadable = assertThrows(AwsException.class,
                () -> CognitoSamlProtocol.metadata(Map.of("MetadataFile", "<not-metadata/>"), "samlidp"));
        assertEquals("Identity provider samlidp has an invalid MetadataFile", unreadable.getMessage());
    }

    @Test
    void authnRequestIsSentWithTheRedirectBindingAndRelayState() {
        Instant now = Instant.parse("2026-12-01T00:00:00.123Z");
        String url = CognitoSamlProtocol.authnRequestUrl(metadata(), "samlidp", POOL_ID, REQUEST_ID, ACS,
                "relay-state", now);
        assertTrue(url.startsWith(SamlTestIdentityProvider.SSO_URL + "?SAMLRequest="), url);
        assertEquals("relay-state", SamlTestIdentityProvider.queryParameter(url, "RelayState"));
        Element request = SamlTestIdentityProvider.authnRequestElement(url);
        assertEquals("AuthnRequest", request.getLocalName());
        assertEquals(REQUEST_ID, request.getAttribute("ID"));
        assertEquals("2026-12-01T00:00:00Z", request.getAttribute("IssueInstant"));
        assertEquals(SamlTestIdentityProvider.SSO_URL, request.getAttribute("Destination"));
        assertEquals(ACS, request.getAttribute("AssertionConsumerServiceURL"));
        assertEquals("urn:oasis:names:tc:SAML:2.0:bindings:HTTP-POST", request.getAttribute("ProtocolBinding"));
        assertEquals("urn:amazon:cognito:sp:" + POOL_ID, request.getElementsByTagNameNS(
                "urn:oasis:names:tc:SAML:2.0:assertion", "Issuer").item(0).getTextContent());
    }

    @Test
    void authnRequestNeedsARedirectSignOnService() {
        String postOnly = IDP.metadata().replaceAll(
                "<md:SingleSignOnService Binding=\"urn:oasis:names:tc:SAML:2.0:bindings:HTTP-Redirect\"[^>]*/>", "");
        CognitoSamlProtocol.Metadata metadata = CognitoSamlProtocol.metadata(Map.of("MetadataFile", postOnly), "samlidp");
        AwsException error = assertThrows(AwsException.class, () -> CognitoSamlProtocol.authnRequestUrl(
                metadata, "samlidp", POOL_ID, REQUEST_ID, ACS, "relay-state", Instant.now()));
        assertEquals("Identity provider samlidp has no SingleSignOnService with the HTTP-Redirect binding",
                error.getMessage());
    }

    @Test
    void responseSignedAtTheResponseLevelIsAccepted() {
        CognitoSamlProtocol.Assertion assertion = verify(spec());
        assertEquals(SamlTestIdentityProvider.ENTITY_ID, assertion.issuer());
        assertEquals("SamlUser@Example.com", assertion.nameId());
        assertEquals(List.of("saml.user@example.com"), assertion.attributes().get("email"));
    }

    @Test
    void responseWithOnlyTheAssertionSignedIsAccepted() {
        SamlTestIdentityProvider.ResponseSpec spec = spec();
        spec.signResponse = false;
        spec.signAssertion = true;
        assertEquals("SamlUser@Example.com", verify(spec).nameId());
    }

    @Test
    void unsignedResponseIsRefused() {
        SamlTestIdentityProvider.ResponseSpec spec = spec();
        spec.signResponse = false;
        assertRefused("No signature found in the SAML Response or the SAML Assertion within the response. ", spec);
    }

    @Test
    void responseSignedByAnotherKeyIsRefused() {
        String otherKey = new SamlTestIdentityProvider().response(spec());
        AwsException error = assertThrows(AwsException.class, () -> CognitoSamlProtocol.verify(
                otherKey, metadata(), POOL_ID, REQUEST_ID, ACS, Instant.now()));
        assertEquals(CognitoSamlProtocol.INVALID_RESPONSE + ": SAML Response signature is invalid. ", error.getMessage());
    }

    @Test
    void certificateOfAnotherAlgorithmListedFirstLeavesTheSigningOneToVerify() {
        String rollover = SamlTestIdentityProvider.metadata(
                SamlTestIdentityProvider.ecCertificateBase64(), IDP.certificateBase64());
        SamlTestIdentityProvider.ResponseSpec spec = spec();
        CognitoSamlProtocol.Assertion assertion = CognitoSamlProtocol.verify(IDP.response(spec),
                CognitoSamlProtocol.metadata(Map.of("MetadataFile", rollover), "samlidp"),
                POOL_ID, REQUEST_ID, ACS, spec.now);
        assertEquals("SamlUser@Example.com", assertion.nameId());
    }

    @Test
    void elementsHiddenInTheAssertionSignatureAreNotRead() {
        SamlTestIdentityProvider.ResponseSpec spec = spec();
        spec.signResponse = false;
        spec.signAssertion = true;
        String forged = "<saml:Subject><saml:NameID>admin@example.com</saml:NameID>"
                + "<saml:SubjectConfirmation Method=\"urn:oasis:names:tc:SAML:2.0:cm:bearer\">"
                + "<saml:SubjectConfirmationData InResponseTo=\"" + REQUEST_ID + "\" Recipient=\"" + ACS + "\"/>"
                + "</saml:SubjectConfirmation></saml:Subject>"
                + "<saml:AttributeStatement><saml:Attribute Name=\"role\"><saml:AttributeValue>admin</saml:AttributeValue>"
                + "</saml:Attribute></saml:AttributeStatement>";
        String response = SamlTestIdentityProvider.addToSignature(IDP.response(spec), "Assertion", false, forged);

        CognitoSamlProtocol.Assertion assertion = CognitoSamlProtocol.verify(
                response, metadata(), POOL_ID, REQUEST_ID, ACS, spec.now);
        assertEquals("SamlUser@Example.com", assertion.nameId());
        assertEquals(Map.of("email", List.of("saml.user@example.com"), "firstName", List.of("Saml")),
                assertion.attributes());
    }

    @Test
    void signatureCarryingAnObjectIsRefused() {
        SamlTestIdentityProvider.ResponseSpec assertionSigned = spec();
        assertionSigned.signResponse = false;
        assertionSigned.signAssertion = true;
        String inAssertion = SamlTestIdentityProvider.addToSignature(IDP.response(assertionSigned), "Assertion", true, "");
        AwsException assertionError = assertThrows(AwsException.class, () -> CognitoSamlProtocol.verify(
                inAssertion, metadata(), POOL_ID, REQUEST_ID, ACS, assertionSigned.now));
        assertEquals(CognitoSamlProtocol.INVALID_RESPONSE + ": SAML Assertion signature is invalid. ",
                assertionError.getMessage());

        SamlTestIdentityProvider.ResponseSpec responseSigned = spec();
        String inResponse = SamlTestIdentityProvider.addToSignature(IDP.response(responseSigned), "Response", true,
                "<x:note xmlns:x=\"urn:example:x\">note</x:note>");
        AwsException responseError = assertThrows(AwsException.class, () -> CognitoSamlProtocol.verify(
                inResponse, metadata(), POOL_ID, REQUEST_ID, ACS, responseSigned.now));
        assertEquals(CognitoSamlProtocol.INVALID_RESPONSE + ": SAML Response signature is invalid. ",
                responseError.getMessage());
    }

    @Test
    void assertionSignedByAnotherKeyIsRefused() {
        SamlTestIdentityProvider.ResponseSpec spec = spec();
        spec.signResponse = false;
        spec.signAssertion = true;
        String otherKey = new SamlTestIdentityProvider().response(spec);
        AwsException error = assertThrows(AwsException.class, () -> CognitoSamlProtocol.verify(
                otherKey, metadata(), POOL_ID, REQUEST_ID, ACS, spec.now));
        assertEquals(CognitoSamlProtocol.INVALID_RESPONSE + ": SAML Assertion signature is invalid. ", error.getMessage());
    }

    @Test
    void responseChangedAfterSigningIsRefused() {
        String xml = new String(Base64.getDecoder().decode(IDP.response(spec())), StandardCharsets.UTF_8);
        String tampered = Base64.getEncoder().encodeToString(
                xml.replace("SamlUser@Example.com", "admin@example.com").getBytes(StandardCharsets.UTF_8));
        AwsException error = assertThrows(AwsException.class, () -> CognitoSamlProtocol.verify(
                tampered, metadata(), POOL_ID, REQUEST_ID, ACS, Instant.now()));
        assertEquals(CognitoSamlProtocol.INVALID_RESPONSE + ": SAML Response signature is invalid. ", error.getMessage());
    }

    @Test
    void responseToAnotherRequestIsRefused() {
        SamlTestIdentityProvider.ResponseSpec spec = spec();
        spec.inResponseTo = "_another-request";
        assertRefused(CognitoSamlProtocol.IN_RESPONSE_TO_MISMATCH, spec);
    }

    @Test
    void responseForAnotherPoolIsRefused() {
        SamlTestIdentityProvider.ResponseSpec spec = spec();
        spec.audience = "urn:amazon:cognito:sp:us-east-1_other";
        assertRefused("Audience restriction in SAML Assertion does not allow it for urn:amazon:cognito:sp:" + POOL_ID + " ",
                spec);
    }

    @Test
    void recipientMustBeTheEndpointWhileDestinationIsNotChecked() {
        SamlTestIdentityProvider.ResponseSpec destination = spec();
        destination.destination = "https://elsewhere.example/acs";
        assertEquals("SamlUser@Example.com", verify(destination).nameId());

        SamlTestIdentityProvider.ResponseSpec recipient = spec();
        recipient.recipient = "https://elsewhere.example/acs";
        assertRefused("SubjectConfirmationData element in SAML response does not contain a matching recipient attribute ",
                recipient);
    }

    @Test
    void assertionWithoutRequestBindingIsRefusedEvenInAFreshResponse() {
        SamlTestIdentityProvider.ResponseSpec unbound = spec();
        unbound.signResponse = false;
        unbound.signAssertion = true;
        unbound.confirmationInResponseTo = null;
        assertRefused(CognitoSamlProtocol.IN_RESPONSE_TO_MISMATCH, unbound);

        SamlTestIdentityProvider.ResponseSpec rewrapped = spec();
        rewrapped.signResponse = false;
        rewrapped.signAssertion = true;
        rewrapped.confirmationInResponseTo = "_an-earlier-request";
        assertRefused(CognitoSamlProtocol.IN_RESPONSE_TO_MISMATCH, rewrapped);
    }

    @Test
    void bearerConfirmationExpiryIsNotChecked() {
        SamlTestIdentityProvider.ResponseSpec spec = spec();
        spec.confirmationExpires = false;
        assertEquals("SamlUser@Example.com", verify(spec).nameId());
    }

    @Test
    void oneAudienceNamingThePoolIsEnough() {
        SamlTestIdentityProvider.ResponseSpec spec = spec();
        spec.otherAudienceRestriction = "https://another-sp.example";
        assertEquals("SamlUser@Example.com", verify(spec).nameId());
    }

    @Test
    void conditionsAllowFiveMinutesOfClockSkew() {
        SamlTestIdentityProvider.ResponseSpec lateButWithinSkew = spec();
        lateButWithinSkew.notOnOrAfter = lateButWithinSkew.now.minus(4, ChronoUnit.MINUTES);
        assertEquals("SamlUser@Example.com", verify(lateButWithinSkew).nameId());

        SamlTestIdentityProvider.ResponseSpec early = spec();
        early.notBefore = early.now.plus(4, ChronoUnit.MINUTES);
        assertEquals("SamlUser@Example.com", verify(early).nameId());
    }

    @Test
    void expiredAssertionIsRefused() {
        SamlTestIdentityProvider.ResponseSpec spec = spec();
        spec.now = Instant.parse("2026-12-01T00:10:00.123Z");
        spec.notOnOrAfter = Instant.parse("2026-12-01T00:04:00Z");
        assertRefused("SAML assertion has expired. Current time 2026-12-01T00:10:00.123Z is greater than "
                + "2026-12-01T00:04:00.000Z in SAML assertion. ", spec);
    }

    @Test
    void assertionNotYetValidIsRefused() {
        SamlTestIdentityProvider.ResponseSpec spec = spec();
        spec.now = Instant.parse("2026-12-01T00:00:00Z");
        spec.notBefore = Instant.parse("2026-12-01T00:06:00Z");
        assertRefused("SAML assertion is not valid yet. Current time 2026-12-01T00:00:00.000Z is less than "
                + "NotBefore 2026-12-01T00:06:00.000Z in SAML assertion. ", spec);
    }

    @Test
    void assertionFromAnotherIssuerIsRefused() {
        SamlTestIdentityProvider.ResponseSpec spec = spec();
        spec.issuer = "https://other-idp.example";
        assertRefused("Invalid SAML metadata. ", spec);
    }

    @Test
    void failedStatusIsRefused() {
        SamlTestIdentityProvider.ResponseSpec spec = spec();
        spec.status = "urn:oasis:names:tc:SAML:2.0:status:Requester";
        AwsException error = assertThrows(CognitoSamlProtocol.Rejected.class, () -> verify(spec));
        assertEquals(CognitoSamlProtocol.STATUS_NOT_SUCCESS, error.getMessage());
    }

    @Test
    void unreadableResponseIsRefused() {
        AwsException error = assertThrows(AwsException.class, () -> CognitoSamlProtocol.verify(
                "not base64!", metadata(), POOL_ID, REQUEST_ID, ACS, Instant.now()));
        assertEquals(CognitoSamlProtocol.INVALID_RESPONSE + ": The response could not be read. ", error.getMessage());
    }

    @Test
    void severalValuesAreFlattenedIntoBracketsAndPercentEncoded() {
        assertEquals("one", CognitoSamlProtocol.mappedValue(List.of("one")));
        assertEquals("[admins, read only, a.b-c*d_e]",
                CognitoSamlProtocol.mappedValue(List.of("admins", "read only", "a.b-c*d_e")));
        assertEquals("[x%2Cy, p%2Bq, r%26s, %E6%97%A5%E6%9C%AC, %5Bz%5D]",
                CognitoSamlProtocol.mappedValue(List.of("x,y", "p+q", "r&s", "\u65e5\u672c", "[z]")));
    }
}
