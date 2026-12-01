package io.floci.aws.services.cognito;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.XmlParser;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;

import javax.xml.crypto.dsig.CanonicalizationMethod;
import javax.xml.crypto.dsig.Reference;
import javax.xml.crypto.dsig.Transform;
import javax.xml.crypto.dsig.XMLSignature;
import javax.xml.crypto.dsig.XMLSignatureFactory;
import javax.xml.crypto.dsig.dom.DOMValidateContext;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.zip.Deflater;

/**
 * The SAML 2.0 side of a user pool's federation with a SAML identity provider: the
 * {@code AuthnRequest} Cognito sends with the HTTP-Redirect binding, and the checks it applies to
 * the {@code Response} the provider posts back to {@code /saml2/idpresponse}.
 *
 * <p>The checks follow "Things to know about SAML IdPs in Amazon Cognito user pools": the
 * response or its assertion is signed with a certificate from the provider's metadata, the
 * assertion's audience is {@code urn:amazon:cognito:sp:<userPoolId>}, its bearer subject
 * confirmation names the pool's {@code saml2/idpresponse} endpoint as its recipient, and, for
 * SP-initiated sign-in, the response answers the request Cognito sent.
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
    // SAML 2.0 core 5.4.4. Any other reference transform is refused before validation.
    private static final Set<String> ALLOWED_TRANSFORMS = Set.of(
            Transform.ENVELOPED, CanonicalizationMethod.EXCLUSIVE, CanonicalizationMethod.EXCLUSIVE_WITH_COMMENTS);
    static final String INVALID_RESPONSE = "Invalid SAML response received";

    private CognitoSamlProtocol() {
    }

    /** What a provider's {@code MetadataFile} says Cognito needs: its entity id, sign-in URL and signing keys. */
    record Metadata(String entityId, String singleSignOnUrl, List<X509Certificate> signingCertificates) {}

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
                if (first(entity, METADATA, "IDPSSODescriptor") != null) {
                    descriptor = entity;
                }
            }
            if (descriptor == null) {
                throw new IllegalArgumentException("no IDPSSODescriptor");
            }
            Element idp = first(descriptor, METADATA, "IDPSSODescriptor");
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
     * its assertion. Every failure is an {@code InvalidParameterException} naming what was wrong.
     */
    static Assertion verify(String encodedResponse, Metadata metadata, String userPoolId, String requestId,
                            String assertionConsumerServiceUrl, Instant now) {
        try {
            Document document = XmlParser.parseDocument(
                    new String(Base64.getMimeDecoder().decode(encodedResponse), StandardCharsets.UTF_8));
            Element response = document.getDocumentElement();
            if (!PROTOCOL.equals(response.getNamespaceURI()) || !"Response".equals(response.getLocalName())) {
                throw invalid("the document is not a SAML Response");
            }
            String status = attribute(first(first(response, PROTOCOL, "Status"), PROTOCOL, "StatusCode"), "Value");
            if (!SUCCESS.equals(status)) {
                throw invalid("the identity provider returned status " + status);
            }
            String destination = trimToNull(response.getAttribute("Destination"));
            if (destination != null && !destination.equals(assertionConsumerServiceUrl)) {
                throw invalid("Destination does not match " + assertionConsumerServiceUrl);
            }
            if (!requestId.equals(response.getAttribute("InResponseTo"))) {
                throw invalid("InResponseTo does not match the authentication request");
            }
            if (!children(response, ASSERTION, "EncryptedAssertion").isEmpty()) {
                throw invalid("encrypted assertions are not supported");
            }
            List<Element> assertions = children(response, ASSERTION, "Assertion");
            if (assertions.size() != 1) {
                throw invalid("the response must carry exactly one Assertion");
            }
            Element assertion = assertions.get(0);
            markId(response);
            markId(assertion);
            boolean responseSigned = verifySignature(response, metadata.signingCertificates());
            boolean assertionSigned = verifySignature(assertion, metadata.signingCertificates());
            if (!responseSigned && !assertionSigned) {
                throw invalid("neither the Response nor the Assertion is signed");
            }

            String issuer = text(assertion, "Issuer");
            if (metadata.entityId() != null && issuer != null && !metadata.entityId().equals(issuer)) {
                throw invalid("Issuer does not match the provider's entityID");
            }
            Element conditions = first(assertion, ASSERTION, "Conditions");
            if (conditions != null) {
                Instant notBefore = instant(conditions.getAttribute("NotBefore"));
                Instant notOnOrAfter = instant(conditions.getAttribute("NotOnOrAfter"));
                if (notBefore != null && now.isBefore(notBefore)) {
                    throw invalid("the assertion is not yet valid");
                }
                if (notOnOrAfter != null && !now.isBefore(notOnOrAfter)) {
                    throw invalid("the assertion has expired");
                }
            }
            String audience = spEntityId(userPoolId);
            if (!hasAudience(conditions, audience)) {
                throw invalid("Audience does not include " + audience);
            }

            Element subject = first(assertion, ASSERTION, "Subject");
            String nameId = text(subject, "NameID");
            if (nameId == null) {
                throw invalid("the assertion has no NameID");
            }
            if (!hasBearerConfirmation(subject, assertionConsumerServiceUrl, requestId, now)) {
                throw invalid("no bearer SubjectConfirmation is valid for " + assertionConsumerServiceUrl);
            }
            return new Assertion(issuer != null ? issuer : metadata.entityId(), nameId, attributes(assertion));
        } catch (AwsException e) {
            throw e;
        } catch (Exception e) {
            throw invalid("the response could not be read");
        }
    }

    /**
     * Each attribute's value as Cognito maps it: a single value as is, and several "flattened into
     * a single comma-delimited string enclosed in the square-bracket characters", each value
     * form-encoded except for alphanumerics and {@code . - * _}.
     */
    static String mappedValue(List<String> values) {
        if (values.size() == 1) {
            return values.get(0);
        }
        List<String> encoded = new ArrayList<>();
        for (String value : values) {
            encoded.add(URLEncoder.encode(value, StandardCharsets.UTF_8));
        }
        return "[" + String.join(",", encoded) + "]";
    }

    private static boolean verifySignature(Element signed, List<X509Certificate> certificates) throws Exception {
        List<Element> signatures = children(signed, DS, "Signature");
        if (signatures.isEmpty()) {
            return false;
        }
        Element signature = signatures.get(0);
        // Checked on the DOM, as AssumeRoleWithSAML does, before any transform can run.
        NodeList transforms = signature.getElementsByTagNameNS(DS, "Transform");
        for (int i = 0; i < transforms.getLength(); i++) {
            if (!ALLOWED_TRANSFORMS.contains(((Element) transforms.item(i)).getAttribute("Algorithm"))) {
                throw invalid("the signature uses an unsupported transform");
            }
        }
        if (certificates.isEmpty()) {
            throw invalid("the provider's metadata has no signing certificate");
        }
        for (X509Certificate certificate : certificates) {
            DOMValidateContext context = new DOMValidateContext(certificate.getPublicKey(), signature);
            context.setProperty("org.jcp.xml.dsig.secureValidation", Boolean.TRUE);
            XMLSignature xmlSignature = XMLSignatureFactory.getInstance("DOM").unmarshalXMLSignature(context);
            List<?> references = xmlSignature.getSignedInfo().getReferences();
            if (references.size() != 1 || !(references.get(0) instanceof Reference reference)
                    || !("#" + signed.getAttribute("ID")).equals(reference.getURI())) {
                throw invalid("the signature does not reference the element it signs");
            }
            if (xmlSignature.validate(context)) {
                return true;
            }
        }
        throw invalid("the signature does not verify with the provider's signing certificate");
    }

    private static boolean hasAudience(Element conditions, String audience) {
        if (conditions == null) {
            return false;
        }
        NodeList audiences = conditions.getElementsByTagNameNS(ASSERTION, "Audience");
        for (int i = 0; i < audiences.getLength(); i++) {
            if (audience.equals(audiences.item(i).getTextContent().trim())) {
                return true;
            }
        }
        return false;
    }

    private static boolean hasBearerConfirmation(Element subject, String recipient, String requestId, Instant now) {
        if (subject == null) {
            return false;
        }
        for (Element confirmation : children(subject, ASSERTION, "SubjectConfirmation")) {
            if (!BEARER.equals(confirmation.getAttribute("Method"))) {
                continue;
            }
            Element data = first(confirmation, ASSERTION, "SubjectConfirmationData");
            if (data == null || !recipient.equals(data.getAttribute("Recipient"))) {
                continue;
            }
            String inResponseTo = trimToNull(data.getAttribute("InResponseTo"));
            if (inResponseTo != null && !inResponseTo.equals(requestId)) {
                continue;
            }
            Instant notOnOrAfter = instant(data.getAttribute("NotOnOrAfter"));
            if (notOnOrAfter != null && !now.isBefore(notOnOrAfter)) {
                continue;
            }
            return true;
        }
        return false;
    }

    private static Map<String, List<String>> attributes(Element assertion) {
        Map<String, List<String>> attributes = new LinkedHashMap<>();
        NodeList elements = assertion.getElementsByTagNameNS(ASSERTION, "Attribute");
        for (int i = 0; i < elements.getLength(); i++) {
            Element attribute = (Element) elements.item(i);
            List<String> values = attributes.computeIfAbsent(attribute.getAttribute("Name"), ignored -> new ArrayList<>());
            NodeList valueElements = attribute.getElementsByTagNameNS(ASSERTION, "AttributeValue");
            for (int j = 0; j < valueElements.getLength(); j++) {
                values.add(valueElements.item(j).getTextContent());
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

    private static void markId(Element element) {
        if (element.hasAttribute("ID")) {
            element.setIdAttribute("ID", true);
        }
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

    private static Element first(Element parent, String namespace, String localName) {
        if (parent == null) {
            return null;
        }
        NodeList nodes = parent.getElementsByTagNameNS(namespace, localName);
        return nodes.getLength() == 0 ? null : (Element) nodes.item(0);
    }

    private static String text(Element parent, String localName) {
        Element element = first(parent, ASSERTION, localName);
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
            throw invalid("a timestamp is not valid: " + text);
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

    private static AwsException invalid(String reason) {
        return new AwsException("InvalidParameterException", INVALID_RESPONSE + ": " + reason, 400);
    }
}
