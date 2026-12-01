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
        return CognitoSamlProtocol.verify(IDP.response(spec), metadata(), POOL_ID, REQUEST_ID, ACS, Instant.now());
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
        assertRefused("neither the Response nor the Assertion is signed", spec);
    }

    @Test
    void responseSignedByAnotherKeyIsRefused() {
        String otherKey = new SamlTestIdentityProvider().response(spec());
        AwsException error = assertThrows(AwsException.class, () -> CognitoSamlProtocol.verify(
                otherKey, metadata(), POOL_ID, REQUEST_ID, ACS, Instant.now()));
        assertEquals(CognitoSamlProtocol.INVALID_RESPONSE
                + ": the signature does not verify with the provider's signing certificate", error.getMessage());
    }

    @Test
    void responseChangedAfterSigningIsRefused() {
        String xml = new String(Base64.getDecoder().decode(IDP.response(spec())), StandardCharsets.UTF_8);
        String tampered = Base64.getEncoder().encodeToString(
                xml.replace("SamlUser@Example.com", "admin@example.com").getBytes(StandardCharsets.UTF_8));
        AwsException error = assertThrows(AwsException.class, () -> CognitoSamlProtocol.verify(
                tampered, metadata(), POOL_ID, REQUEST_ID, ACS, Instant.now()));
        assertEquals(CognitoSamlProtocol.INVALID_RESPONSE
                + ": the signature does not verify with the provider's signing certificate", error.getMessage());
    }

    @Test
    void responseToAnotherRequestIsRefused() {
        SamlTestIdentityProvider.ResponseSpec spec = spec();
        spec.inResponseTo = "_another-request";
        assertRefused("InResponseTo does not match the authentication request", spec);
    }

    @Test
    void responseForAnotherPoolIsRefused() {
        SamlTestIdentityProvider.ResponseSpec spec = spec();
        spec.audience = "urn:amazon:cognito:sp:us-east-1_other";
        assertRefused("Audience does not include urn:amazon:cognito:sp:" + POOL_ID, spec);
    }

    @Test
    void responseForAnotherEndpointIsRefused() {
        SamlTestIdentityProvider.ResponseSpec destination = spec();
        destination.destination = "https://elsewhere.example/acs";
        assertRefused("Destination does not match " + ACS, destination);

        SamlTestIdentityProvider.ResponseSpec recipient = spec();
        recipient.recipient = "https://elsewhere.example/acs";
        assertRefused("no bearer SubjectConfirmation is valid for " + ACS, recipient);
    }

    @Test
    void expiredAssertionIsRefused() {
        SamlTestIdentityProvider.ResponseSpec spec = spec();
        spec.notOnOrAfter = Instant.now().minus(1, ChronoUnit.MINUTES);
        assertRefused("the assertion has expired", spec);
    }

    @Test
    void assertionFromAnotherIssuerIsRefused() {
        SamlTestIdentityProvider.ResponseSpec spec = spec();
        spec.issuer = "https://other-idp.example";
        assertRefused("Issuer does not match the provider's entityID", spec);
    }

    @Test
    void failedStatusIsRefused() {
        SamlTestIdentityProvider.ResponseSpec spec = spec();
        spec.status = "urn:oasis:names:tc:SAML:2.0:status:Requester";
        assertRefused("the identity provider returned status urn:oasis:names:tc:SAML:2.0:status:Requester", spec);
    }

    @Test
    void unreadableResponseIsRefused() {
        AwsException error = assertThrows(AwsException.class, () -> CognitoSamlProtocol.verify(
                "not base64!", metadata(), POOL_ID, REQUEST_ID, ACS, Instant.now()));
        assertEquals(CognitoSamlProtocol.INVALID_RESPONSE + ": the response could not be read", error.getMessage());
    }

    @Test
    void severalValuesAreFlattenedIntoBracketsAndFormEncoded() {
        assertEquals("one", CognitoSamlProtocol.mappedValue(List.of("one")));
        assertEquals("[admins,read+only,a.b-c*d_e]",
                CognitoSamlProtocol.mappedValue(List.of("admins", "read only", "a.b-c*d_e")));
    }
}
