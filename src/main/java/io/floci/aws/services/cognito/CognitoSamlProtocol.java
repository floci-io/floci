package io.floci.aws.services.cognito;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.SamlSignatures;
import io.floci.aws.core.common.XmlParser;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;

import javax.xml.crypto.dsig.XMLSignatureException;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.Deflater;

/**
 * The SAML 2.0 side of a user pool's federation with a SAML identity provider: the
 * {@code AuthnRequest} Cognito sends with the HTTP-Redirect binding, and the checks it applies to
 * the {@code Response} the provider posts back to {@code /saml2/idpresponse}.
 *
 * <p>The checks, and the messages they fail with, are what a user pool answered when sent
 * responses that each break one of them: the response or its assertion is signed with a
 * certificate from the provider's metadata, the assertion's issuer is the metadata's entity ID and
 * one of its audiences is {@code urn:amazon:cognito:sp:<userPoolId>}, it is within its
 * {@code Conditions} window give or take five minutes, and a bearer subject confirmation names the
 * pool's {@code saml2/idpresponse} endpoint as its recipient. The response and that confirmation
 * both answer the request Cognito sent ({@code InResponseTo}). Cognito does not check the
 * response's {@code Destination} or the confirmation's {@code NotOnOrAfter}.
 */
final class CognitoSamlProtocol {

    static final String PROVIDER_TYPE = "SAML";

    private static final String PROTOCOL = "urn:oasis:names:tc:SAML:2.0:protocol";
    private static final String ASSERTION = "urn:oasis:names:tc:SAML:2.0:assertion";
    private static final String METADATA = "urn:oasis:names:tc:SAML:2.0:metadata";
    private static final String DS = "http://www.w3.org/2000/09/xmldsig#";
    private static final String REDIRECT_BINDING = "urn:oasis:names:tc:SAML:2.0:bindings:HTTP-Redirect";
    private static final String POST_BINDING = "urn:oasis:names:tc:SAML:2.0:bindings:HTTP-POST";
    private static final String SUCCESS = "urn:oasis:names:tc:SAML:2.0:status:Success";
    private static final String BEARER = "urn:oasis:names:tc:SAML:2.0:cm:bearer";
    private static final String UNSPECIFIED_NAME_ID = "urn:oasis:names:tc:SAML:1.1:nameid-format:unspecified";
    static final String INVALID_RESPONSE = "Invalid SAML response received";
    static final String IN_RESPONSE_TO_MISMATCH = "InResponseTo attribute in the SAML response does not match "
            + "the ID that was sent with the SAML authentication request ";
    static final String STATUS_NOT_SUCCESS =
            "Error in SAML request to Identity Provider: SAML response status was not success. ";
    private static final Duration CLOCK_SKEW = Duration.ofMinutes(5);
    private static final DateTimeFormatter TIMESTAMP =
            DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'").withZone(ZoneOffset.UTC);

    private CognitoSamlProtocol() {
    }

    /** What a provider's {@code MetadataFile} says Cognito needs: its entity id, sign-in URL and signing keys. */
    record Metadata(String entityId, String singleSignOnUrl, List<X509Certificate> signingCertificates) {}

    /**
     * A response Cognito refuses. Cognito sends the browser back to the relying party's callback with
     * {@code error=server_error} and this message as {@code error_description}.
     */
    static final class Rejected extends AwsException {
        Rejected(String message) {
            super("InvalidParameterException", message, 400);
        }
    }

    /** A verified assertion: who issued it, the subject's {@code NameID}, and every attribute's values in order. */
    record Assertion(String issuer, String nameId, Map<String, List<String>> attributes) {}

    static String spEntityId(String userPoolId) {
        return "urn:amazon:cognito:sp:" + userPoolId;
    }

    /** The request id of the {@code AuthnRequest} sent for a federation transaction, an XML NCName. */
    static String requestId(String state) {
        return "_" + state;
    }

    static Metadata metadata(Map<String, String> providerDetails, String providerName) {
        String file = providerDetails == null ? null : providerDetails.get("MetadataFile");
        if (file == null || file.isBlank()) {
            throw new AwsException("InvalidParameterException", "Identity provider " + providerName
                    + " does not have a MetadataFile configured", 400);
        }
        try {
            Document document = XmlParser.parseDocument(file);
            Element descriptor = null;
            NodeList entities = document.getElementsByTagNameNS(METADATA, "EntityDescriptor");
            for (int i = 0; i < entities.getLength() && descriptor == null; i++) {
                Element entity = (Element) entities.item(i);
                if (child(entity, METADATA, "IDPSSODescriptor") != null) {
                    descriptor = entity;
                }
            }
            if (descriptor == null) {
                throw new IllegalArgumentException("no IDPSSODescriptor");
            }
            Element idp = child(descriptor, METADATA, "IDPSSODescriptor");
            String singleSignOnUrl = null;
            NodeList services = idp.getElementsByTagNameNS(METADATA, "SingleSignOnService");
            for (int i = 0; i < services.getLength() && singleSignOnUrl == null; i++) {
                Element service = (Element) services.item(i);
                if (REDIRECT_BINDING.equals(service.getAttribute("Binding"))) {
                    singleSignOnUrl = trimToNull(service.getAttribute("Location"));
                }
            }
            List<X509Certificate> certificates = new ArrayList<>();
            NodeList keys = idp.getElementsByTagNameNS(METADATA, "KeyDescriptor");
            for (int i = 0; i < keys.getLength(); i++) {
                Element key = (Element) keys.item(i);
                String use = key.getAttribute("use");
                if (!use.isEmpty() && !"signing".equals(use)) {
                    continue;
                }
                NodeList encoded = key.getElementsByTagNameNS(DS, "X509Certificate");
                for (int j = 0; j < encoded.getLength(); j++) {
                    certificates.add(certificate(encoded.item(j).getTextContent()));
                }
            }
            return new Metadata(trimToNull(descriptor.getAttribute("entityID")), singleSignOnUrl,
                    List.copyOf(certificates));
        } catch (AwsException e) {
            throw e;
        } catch (Exception e) {
            throw new AwsException("InvalidParameterException", "Identity provider " + providerName
                    + " has an invalid MetadataFile", 400);
        }
    }

    /**
     * The URL the browser is sent to: the provider's HTTP-Redirect sign-in endpoint carrying a
     * DEFLATE-encoded, unsigned {@code AuthnRequest} and the transaction's {@code RelayState}.
     */
    static String authnRequestUrl(Metadata metadata, String providerName, String userPoolId, String requestId,
                                  String assertionConsumerServiceUrl, String relayState, Instant now) {
        if (metadata.singleSignOnUrl() == null) {
            throw new AwsException("InvalidParameterException", "Identity provider " + providerName
                    + " has no SingleSignOnService with the HTTP-Redirect binding", 400);
        }
        String request = "<samlp:AuthnRequest xmlns:samlp=\"" + PROTOCOL + "\" xmlns:saml=\"" + ASSERTION + "\""
                + " ID=\"" + escape(requestId) + "\" Version=\"2.0\""
                + " IssueInstant=\"" + now.truncatedTo(ChronoUnit.SECONDS) + "\""
                + " Destination=\"" + escape(metadata.singleSignOnUrl()) + "\""
                + " AssertionConsumerServiceURL=\"" + escape(assertionConsumerServiceUrl) + "\""
                + " ProtocolBinding=\"" + POST_BINDING + "\">"
                + "<saml:Issuer>" + escape(spEntityId(userPoolId)) + "</saml:Issuer>"
                + "<samlp:NameIDPolicy Format=\"" + UNSPECIFIED_NAME_ID + "\" AllowCreate=\"true\"/>"
                + "</samlp:AuthnRequest>";
        String endpoint = metadata.singleSignOnUrl();
        return endpoint + (endpoint.contains("?") ? '&' : '?')
                + "SAMLRequest=" + URLEncoder.encode(deflate(request), StandardCharsets.UTF_8)
                + "&RelayState=" + URLEncoder.encode(relayState, StandardCharsets.UTF_8);
    }

    /**
     * Verifies a posted {@code SAMLResponse} answering the request {@code requestId}, and returns
     * its assertion. Every failure is a {@link Rejected} carrying Cognito's message.
     */
    static Assertion verify(String encodedResponse, Metadata metadata, String userPoolId, String requestId,
                            String assertionConsumerServiceUrl, Instant now) {
        try {
            Document document = XmlParser.parseDocument(
                    new String(Base64.getMimeDecoder().decode(encodedResponse), StandardCharsets.UTF_8));
            Element response = document.getDocumentElement();
            if (!PROTOCOL.equals(response.getNamespaceURI()) || !"Response".equals(response.getLocalName())) {
                throw invalid("The document is not a SAML Response. ");
            }
            String status = attribute(child(child(response, PROTOCOL, "Status"), PROTOCOL, "StatusCode"), "Value");
            if (!SUCCESS.equals(status)) {
                throw new Rejected(STATUS_NOT_SUCCESS);
            }
            if (!children(response, ASSERTION, "EncryptedAssertion").isEmpty()) {
                throw invalid("Encrypted assertions are not supported. ");
            }
            List<Element> assertions = children(response, ASSERTION, "Assertion");
            if (assertions.size() != 1) {
                throw invalid("The response must carry exactly one Assertion. ");
            }
            Element assertion = assertions.get(0);
            boolean responseSigned = verifySignature(response, metadata.signingCertificates());
            boolean assertionSigned = verifySignature(assertion, metadata.signingCertificates());
            if (!responseSigned && !assertionSigned) {
                throw invalid("No signature found in the SAML Response or the SAML Assertion within the response. ");
            }
            if (!requestId.equals(response.getAttribute("InResponseTo"))) {
                throw invalid(IN_RESPONSE_TO_MISMATCH);
            }

            String issuer = text(assertion, "Issuer");
            if (metadata.entityId() != null && issuer != null && !metadata.entityId().equals(issuer)) {
                throw invalid("Invalid SAML metadata. ");
            }
            Element conditions = child(assertion, ASSERTION, "Conditions");
            if (conditions != null) {
                Instant notBefore = instant(conditions.getAttribute("NotBefore"));
                Instant notOnOrAfter = instant(conditions.getAttribute("NotOnOrAfter"));
                if (notBefore != null && now.plus(CLOCK_SKEW).isBefore(notBefore)) {
                    throw invalid("SAML assertion is not valid yet. Current time " + TIMESTAMP.format(now)
                            + " is less than NotBefore " + TIMESTAMP.format(notBefore) + " in SAML assertion. ");
                }
                if (notOnOrAfter != null && !now.isBefore(notOnOrAfter.plus(CLOCK_SKEW))) {
                    throw invalid("SAML assertion has expired. Current time " + TIMESTAMP.format(now)
                            + " is greater than " + TIMESTAMP.format(notOnOrAfter) + " in SAML assertion. ");
                }
            }
            String audience = spEntityId(userPoolId);
            if (!hasAudience(conditions, audience)) {
                throw invalid("Audience restriction in SAML Assertion does not allow it for " + audience + " ");
            }

            Element subject = child(assertion, ASSERTION, "Subject");
            String nameId = text(subject, "NameID");
            if (nameId == null) {
                throw invalid("The assertion has no NameID. ");
            }
            List<Element> confirmations = bearerConfirmations(subject, assertionConsumerServiceUrl);
            if (confirmations.isEmpty()) {
                throw invalid("SubjectConfirmationData element in SAML response does not contain a matching "
                        + "recipient attribute ");
            }
            // When only the assertion is signed, this InResponseTo is what ties it to the request.
            if (confirmations.stream().noneMatch(data -> requestId.equals(data.getAttribute("InResponseTo")))) {
                throw invalid(IN_RESPONSE_TO_MISMATCH);
            }
            return new Assertion(issuer != null ? issuer : metadata.entityId(), nameId, attributes(assertion));
        } catch (AwsException e) {
            throw e;
        } catch (Exception e) {
            throw invalid("The response could not be read. ");
        }
    }

    /**
     * Each attribute's value as Cognito maps it: a single value as is, and several in square
     * brackets, separated by a comma and a space, each value percent-encoded except for
     * alphanumerics, spaces and {@code . - * _}.
     */
    static String mappedValue(List<String> values) {
        if (values.size() == 1) {
            return values.get(0);
        }
        List<String> encoded = new ArrayList<>();
        for (String value : values) {
            encoded.add(URLEncoder.encode(value, StandardCharsets.UTF_8).replace('+', ' '));
        }
        return "[" + String.join(", ", encoded) + "]";
    }

    /**
     * Whether {@code signed}, the {@code Response} or the {@code Assertion}, carries a signature;
     * if it does, it must verify with one of {@code certificates}. A user pool also refuses a
     * signature carrying a {@code ds:Object}.
     */
    private static boolean verifySignature(Element signed, List<X509Certificate> certificates) throws Exception {
        List<Element> signatures = children(signed, DS, "Signature");
        if (signatures.isEmpty()) {
            return false;
        }
        if (certificates.isEmpty()) {
            throw invalid("The provider's metadata has no signing certificate. ");
        }
        String invalidSignature = "SAML " + signed.getLocalName() + " signature is invalid. ";
        Element signature = signatures.get(0);
        if (!children(signature, DS, "Object").isEmpty()) {
            throw invalid(invalidSignature);
        }
        for (X509Certificate certificate : certificates) {
            try {
                if (SamlSignatures.validates(signed, signature, certificate.getPublicKey())) {
                    return true;
                }
            } catch (SamlSignatures.Rejected e) {
                throw invalid(invalidSignature);
            } catch (XMLSignatureException ignored) {
                // A key of another algorithm or size throws rather than failing; the next one may be the signer's.
            }
        }
        throw invalid(invalidSignature);
    }

    /** Cognito accepts an assertion one of whose audiences is the pool, whatever its other restrictions say. */
    private static boolean hasAudience(Element conditions, String audience) {
        if (conditions == null) {
            return false;
        }
        for (Element restriction : children(conditions, ASSERTION, "AudienceRestriction")) {
            for (Element element : children(restriction, ASSERTION, "Audience")) {
                if (audience.equals(element.getTextContent().trim())) {
                    return true;
                }
            }
        }
        return false;
    }

    /** The {@code SubjectConfirmationData} of each bearer confirmation naming {@code recipient}. */
    private static List<Element> bearerConfirmations(Element subject, String recipient) {
        List<Element> result = new ArrayList<>();
        if (subject == null) {
            return result;
        }
        for (Element confirmation : children(subject, ASSERTION, "SubjectConfirmation")) {
            Element data = child(confirmation, ASSERTION, "SubjectConfirmationData");
            if (BEARER.equals(confirmation.getAttribute("Method")) && data != null
                    && recipient.equals(data.getAttribute("Recipient"))) {
                result.add(data);
            }
        }
        return result;
    }

    private static Map<String, List<String>> attributes(Element assertion) {
        Map<String, List<String>> attributes = new LinkedHashMap<>();
        for (Element statement : children(assertion, ASSERTION, "AttributeStatement")) {
            for (Element attribute : children(statement, ASSERTION, "Attribute")) {
                List<String> values = attributes.computeIfAbsent(attribute.getAttribute("Name"),
                        ignored -> new ArrayList<>());
                for (Element value : children(attribute, ASSERTION, "AttributeValue")) {
                    values.add(value.getTextContent());
                }
            }
        }
        return attributes;
    }

    private static String deflate(String xml) {
        Deflater deflater = new Deflater(Deflater.DEFAULT_COMPRESSION, true);
        deflater.setInput(xml.getBytes(StandardCharsets.UTF_8));
        deflater.finish();
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buffer = new byte[1024];
        while (!deflater.finished()) {
            out.write(buffer, 0, deflater.deflate(buffer));
        }
        deflater.end();
        return Base64.getEncoder().encodeToString(out.toByteArray());
    }

    private static X509Certificate certificate(String encoded) throws Exception {
        byte[] der = Base64.getMimeDecoder().decode(encoded.trim());
        return (X509Certificate) CertificateFactory.getInstance("X.509")
                .generateCertificate(new ByteArrayInputStream(der));
    }

    private static List<Element> children(Element parent, String namespace, String localName) {
        List<Element> result = new ArrayList<>();
        for (Node child = parent.getFirstChild(); child != null; child = child.getNextSibling()) {
            if (child instanceof Element element && namespace.equals(element.getNamespaceURI())
                    && localName.equals(element.getLocalName())) {
                result.add(element);
            }
        }
        return result;
    }

    /**
     * The first child element of that name. Never a deeper descendant: the enveloped signature
     * leaves its own {@code ds:Signature} out of the digest, so an element placed inside it is
     * not signed.
     */
    private static Element child(Element parent, String namespace, String localName) {
        if (parent == null) {
            return null;
        }
        List<Element> elements = children(parent, namespace, localName);
        return elements.isEmpty() ? null : elements.get(0);
    }

    private static String text(Element parent, String localName) {
        Element element = child(parent, ASSERTION, localName);
        return element == null ? null : trimToNull(element.getTextContent());
    }

    private static String attribute(Element element, String name) {
        return element == null ? null : trimToNull(element.getAttribute(name));
    }

    private static Instant instant(String text) {
        if (text == null || text.isBlank()) {
            return null;
        }
        try {
            return Instant.parse(text);
        } catch (DateTimeParseException e) {
            throw invalid("A timestamp is not valid: " + text + ". ");
        }
    }

    private static String escape(String value) {
        return value.replace("&", "&amp;").replace("\"", "&quot;").replace("<", "&lt;").replace(">", "&gt;");
    }

    private static String trimToNull(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    private static Rejected invalid(String reason) {
        return new Rejected(INVALID_RESPONSE + ": " + reason);
    }
}
