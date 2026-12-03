package io.floci.aws.services.cognito;

import io.floci.aws.core.common.XmlParser;
import org.bouncycastle.asn1.x500.X500Name;
import org.bouncycastle.cert.X509CertificateHolder;
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter;
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder;
import org.bouncycastle.jce.provider.BouncyCastleProvider;
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.Node;

import javax.xml.crypto.dsig.CanonicalizationMethod;
import javax.xml.crypto.dsig.DigestMethod;
import javax.xml.crypto.dsig.Reference;
import javax.xml.crypto.dsig.SignatureMethod;
import javax.xml.crypto.dsig.SignedInfo;
import javax.xml.crypto.dsig.Transform;
import javax.xml.crypto.dsig.XMLSignatureFactory;
import javax.xml.crypto.dsig.dom.DOMSignContext;
import javax.xml.crypto.dsig.keyinfo.KeyInfo;
import javax.xml.crypto.dsig.keyinfo.KeyInfoFactory;
import javax.xml.crypto.dsig.spec.C14NMethodParameterSpec;
import javax.xml.crypto.dsig.spec.TransformParameterSpec;
import javax.xml.transform.OutputKeys;
import javax.xml.transform.Transformer;
import javax.xml.transform.TransformerFactory;
import javax.xml.transform.dom.DOMSource;
import javax.xml.transform.stream.StreamResult;
import java.io.ByteArrayOutputStream;
import java.io.StringWriter;
import java.math.BigInteger;
import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.Security;
import java.security.cert.X509Certificate;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Base64;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.Inflater;

/**
 * A SAML identity provider for tests: a signing key and certificate, the metadata document a user
 * pool registers it with, and signed responses built the way an IdP sends them.
 */
final class SamlTestIdentityProvider {

    static final String ENTITY_ID = "https://idp.example/saml";
    static final String SSO_URL = "https://idp.example/sso";
    private static final String ASSERTION = "urn:oasis:names:tc:SAML:2.0:assertion";
    private static final String DS = "http://www.w3.org/2000/09/xmldsig#";

    private final KeyPair keys;
    private final X509Certificate certificate;

    SamlTestIdentityProvider() {
        try {
            KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
            generator.initialize(2048);
            keys = generator.generateKeyPair();
            certificate = selfSigned(keys, "SHA256withRSA");
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    String metadata() {
        return metadata(certificateBase64());
    }

    String certificateBase64() {
        try {
            return Base64.getEncoder().encodeToString(certificate.getEncoded());
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    /** A signing certificate for an EC key, which no response here is signed with. */
    static String ecCertificateBase64() {
        try {
            KeyPairGenerator generator = KeyPairGenerator.getInstance("EC");
            generator.initialize(256);
            return Base64.getEncoder().encodeToString(selfSigned(generator.generateKeyPair(), "SHA256withECDSA").getEncoded());
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    /** Metadata listing a signing {@code KeyDescriptor} for each certificate, in order. */
    static String metadata(String... certificatesBase64) {
        StringBuilder keyDescriptors = new StringBuilder();
        for (String certificateBase64 : certificatesBase64) {
            keyDescriptors.append("<md:KeyDescriptor use=\"signing\"><ds:KeyInfo xmlns:ds=\"").append(DS).append("\">")
                    .append("<ds:X509Data><ds:X509Certificate>").append(certificateBase64)
                    .append("</ds:X509Certificate></ds:X509Data></ds:KeyInfo></md:KeyDescriptor>");
        }
        return "<md:EntityDescriptor xmlns:md=\"urn:oasis:names:tc:SAML:2.0:metadata\" entityID=\"" + ENTITY_ID + "\">"
                + "<md:IDPSSODescriptor protocolSupportEnumeration=\"urn:oasis:names:tc:SAML:2.0:protocol\">"
                + keyDescriptors
                + "<md:SingleSignOnService Binding=\"urn:oasis:names:tc:SAML:2.0:bindings:HTTP-POST\""
                + " Location=\"" + SSO_URL + "/post\"/>"
                + "<md:SingleSignOnService Binding=\"urn:oasis:names:tc:SAML:2.0:bindings:HTTP-Redirect\""
                + " Location=\"" + SSO_URL + "\"/>"
                + "</md:IDPSSODescriptor></md:EntityDescriptor>";
    }

    /** What the response is built from; each test changes the parts it is about. */
    static final class ResponseSpec {
        String inResponseTo;
        /** The bearer confirmation's {@code InResponseTo}, which only an assertion's signature covers; omitted when null. */
        String confirmationInResponseTo;
        /** Whether the bearer confirmation carries a {@code NotOnOrAfter}. */
        boolean confirmationExpires = true;
        String destination;
        String recipient;
        String audience;
        /** The audience of a second {@code AudienceRestriction}, or none when null. */
        String otherAudienceRestriction;
        String nameId = "SamlUser@Example.com";
        String issuer = ENTITY_ID;
        String status = "urn:oasis:names:tc:SAML:2.0:status:Success";
        /** The IdP's time, which a Quarkus test takes from the server's clock. */
        Instant now = Instant.now();
        /** When the assertion expires; five minutes after {@link #now} when left null. */
        Instant notOnOrAfter;
        /** When the assertion starts to be valid; a minute before {@link #now} when left null. */
        Instant notBefore;
        Map<String, List<String>> attributes = new LinkedHashMap<>();
        boolean signResponse = true;
        boolean signAssertion;

        ResponseSpec(String userPoolId, String requestId, String assertionConsumerServiceUrl) {
            inResponseTo = requestId;
            confirmationInResponseTo = requestId;
            destination = assertionConsumerServiceUrl;
            recipient = assertionConsumerServiceUrl;
            audience = "urn:amazon:cognito:sp:" + userPoolId;
            attributes.put("email", List.of("saml.user@example.com"));
            attributes.put("firstName", List.of("Saml"));
        }
    }

    /** The base64 {@code SAMLResponse} form value for {@code spec}. */
    String response(ResponseSpec spec) {
        String issueInstant = spec.now.truncatedTo(ChronoUnit.SECONDS).toString();
        Instant notOnOrAfter = spec.notOnOrAfter != null ? spec.notOnOrAfter : spec.now.plus(5, ChronoUnit.MINUTES);
        StringBuilder attributes = new StringBuilder();
        for (Map.Entry<String, List<String>> attribute : spec.attributes.entrySet()) {
            attributes.append("<saml:Attribute Name=\"").append(attribute.getKey()).append("\">");
            for (String value : attribute.getValue()) {
                attributes.append("<saml:AttributeValue>").append(value).append("</saml:AttributeValue>");
            }
            attributes.append("</saml:Attribute>");
        }
        String xml = "<samlp:Response xmlns:samlp=\"urn:oasis:names:tc:SAML:2.0:protocol\""
                + " xmlns:saml=\"urn:oasis:names:tc:SAML:2.0:assertion\" ID=\"_response\" Version=\"2.0\""
                + " IssueInstant=\"" + issueInstant + "\" Destination=\"" + spec.destination + "\""
                + " InResponseTo=\"" + spec.inResponseTo + "\">"
                + "<saml:Issuer>" + spec.issuer + "</saml:Issuer>"
                + "<samlp:Status><samlp:StatusCode Value=\"" + spec.status + "\"/></samlp:Status>"
                + "<saml:Assertion ID=\"_assertion\" Version=\"2.0\" IssueInstant=\"" + issueInstant + "\">"
                + "<saml:Issuer>" + spec.issuer + "</saml:Issuer>"
                + "<saml:Subject><saml:NameID Format=\"urn:oasis:names:tc:SAML:1.1:nameid-format:emailAddress\">"
                + spec.nameId + "</saml:NameID>"
                + "<saml:SubjectConfirmation Method=\"urn:oasis:names:tc:SAML:2.0:cm:bearer\">"
                + "<saml:SubjectConfirmationData"
                + (spec.confirmationInResponseTo != null
                        ? " InResponseTo=\"" + spec.confirmationInResponseTo + "\"" : "")
                + (spec.confirmationExpires ? " NotOnOrAfter=\"" + notOnOrAfter + "\"" : "")
                + " Recipient=\"" + spec.recipient + "\"/>"
                + "</saml:SubjectConfirmation></saml:Subject>"
                + "<saml:Conditions NotBefore=\"" + (spec.notBefore != null ? spec.notBefore : spec.now.minusSeconds(60)) + "\""
                + " NotOnOrAfter=\"" + notOnOrAfter + "\">"
                + "<saml:AudienceRestriction><saml:Audience>" + spec.audience + "</saml:Audience>"
                + "</saml:AudienceRestriction>"
                + (spec.otherAudienceRestriction != null
                        ? "<saml:AudienceRestriction><saml:Audience>" + spec.otherAudienceRestriction
                                + "</saml:Audience></saml:AudienceRestriction>" : "")
                + "</saml:Conditions>"
                + "<saml:AttributeStatement>" + attributes + "</saml:AttributeStatement>"
                + "</saml:Assertion></samlp:Response>";
        try {
            Document document = XmlParser.parseDocument(xml);
            Element response = document.getDocumentElement();
            Element assertion = (Element) response.getElementsByTagNameNS(
                    "urn:oasis:names:tc:SAML:2.0:assertion", "Assertion").item(0);
            if (spec.signAssertion) {
                sign(assertion);
            }
            if (spec.signResponse) {
                sign(response);
            }
            return Base64.getEncoder().encodeToString(serialize(document).getBytes(StandardCharsets.UTF_8));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    /** The {@code AuthnRequest} carried by an HTTP-Redirect URL's {@code SAMLRequest}, inflated. */
    static String authnRequest(String redirectUrl) {
        try {
            byte[] deflated = Base64.getDecoder().decode(queryParameter(redirectUrl, "SAMLRequest"));
            Inflater inflater = new Inflater(true);
            inflater.setInput(deflated);
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buffer = new byte[1024];
            while (!inflater.finished()) {
                out.write(buffer, 0, inflater.inflate(buffer));
            }
            return out.toString(StandardCharsets.UTF_8);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    static Element authnRequestElement(String redirectUrl) {
        try {
            return XmlParser.parseDocument(authnRequest(redirectUrl)).getDocumentElement();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    static String queryParameter(String url, String name) {
        String query = URI.create(url).getRawQuery();
        for (String pair : query.split("&")) {
            int separator = pair.indexOf('=');
            if (URLDecoder.decode(pair.substring(0, separator), StandardCharsets.UTF_8).equals(name)) {
                return URLDecoder.decode(pair.substring(separator + 1), StandardCharsets.UTF_8);
            }
        }
        return null;
    }

    /**
     * {@code encodedResponse} with {@code xml} added to the signature of its {@code signed} element,
     * {@code "Response"} or {@code "Assertion"}: inside the signature's {@code ds:KeyInfo}, or as a
     * {@code ds:Object} when {@code asObject}. The enveloped signature leaves both out of its digest.
     */
    static String addToSignature(String encodedResponse, String signed, boolean asObject, String xml) {
        try {
            Document document = XmlParser.parseDocument(
                    new String(Base64.getDecoder().decode(encodedResponse), StandardCharsets.UTF_8));
            Element element = "Response".equals(signed) ? document.getDocumentElement()
                    : child(document.getDocumentElement(), ASSERTION, "Assertion");
            Element signature = child(element, DS, "Signature");
            Element target = asObject ? document.createElementNS(DS, "ds:Object") : child(signature, DS, "KeyInfo");
            Element added = XmlParser.parseDocument(
                    "<added xmlns:saml=\"" + ASSERTION + "\">" + xml + "</added>").getDocumentElement();
            for (Node node = added.getFirstChild(); node != null; node = node.getNextSibling()) {
                target.appendChild(document.importNode(node, true));
            }
            if (asObject) {
                signature.appendChild(target);
            }
            return Base64.getEncoder().encodeToString(serialize(document).getBytes(StandardCharsets.UTF_8));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static Element child(Element parent, String namespace, String localName) {
        for (Node node = parent.getFirstChild(); node != null; node = node.getNextSibling()) {
            if (node instanceof Element element && namespace.equals(element.getNamespaceURI())
                    && localName.equals(element.getLocalName())) {
                return element;
            }
        }
        return null;
    }

    private static X509Certificate selfSigned(KeyPair keys, String algorithm) throws Exception {
        Security.addProvider(new BouncyCastleProvider());
        Instant now = Instant.now();
        X500Name name = new X500Name("CN=Floci SAML test IdP");
        X509CertificateHolder holder = new JcaX509v3CertificateBuilder(name, BigInteger.ONE,
                Date.from(now.minusSeconds(60)), Date.from(now.plusSeconds(3600)), name, keys.getPublic())
                .build(new JcaContentSignerBuilder(algorithm).setProvider("BC").build(keys.getPrivate()));
        return new JcaX509CertificateConverter().setProvider("BC").getCertificate(holder);
    }

    private void sign(Element element) throws Exception {
        element.setIdAttribute("ID", true);
        XMLSignatureFactory factory = XMLSignatureFactory.getInstance("DOM");
        Reference reference = factory.newReference("#" + element.getAttribute("ID"),
                factory.newDigestMethod(DigestMethod.SHA256, null),
                List.of(factory.newTransform(Transform.ENVELOPED, (TransformParameterSpec) null),
                        factory.newTransform(CanonicalizationMethod.EXCLUSIVE, (TransformParameterSpec) null)),
                null, null);
        SignedInfo signedInfo = factory.newSignedInfo(
                factory.newCanonicalizationMethod(CanonicalizationMethod.EXCLUSIVE, (C14NMethodParameterSpec) null),
                factory.newSignatureMethod(SignatureMethod.RSA_SHA256, null), List.of(reference));
        KeyInfoFactory keyInfoFactory = factory.getKeyInfoFactory();
        KeyInfo keyInfo = keyInfoFactory.newKeyInfo(List.of(keyInfoFactory.newX509Data(List.of(certificate))));
        // The schema puts the signature right after the element's Issuer.
        Node issuer = element.getElementsByTagNameNS("urn:oasis:names:tc:SAML:2.0:assertion", "Issuer").item(0);
        DOMSignContext context = new DOMSignContext(keys.getPrivate(), element, issuer.getNextSibling());
        factory.newXMLSignature(signedInfo, keyInfo).sign(context);
    }

    private static String serialize(Document document) throws Exception {
        Transformer transformer = TransformerFactory.newInstance().newTransformer();
        transformer.setOutputProperty(OutputKeys.OMIT_XML_DECLARATION, "yes");
        StringWriter writer = new StringWriter();
        transformer.transform(new DOMSource(document), new StreamResult(writer));
        return writer.toString();
    }
}
