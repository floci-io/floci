package io.floci.aws.core.common;

import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;

import javax.xml.crypto.MarshalException;
import javax.xml.crypto.dsig.CanonicalizationMethod;
import javax.xml.crypto.dsig.Reference;
import javax.xml.crypto.dsig.Transform;
import javax.xml.crypto.dsig.XMLSignature;
import javax.xml.crypto.dsig.XMLSignatureException;
import javax.xml.crypto.dsig.XMLSignatureFactory;
import javax.xml.crypto.dsig.dom.DOMValidateContext;
import java.security.PublicKey;
import java.util.List;
import java.util.Set;

/**
 * The enveloped signature over a SAML element, as SAML 2.0 core 5.4 profiles XML Signature, and as
 * both STS's {@code AssumeRoleWithSAML} and Cognito's {@code saml2/idpresponse} accept it: the only
 * reference transforms are enveloped-signature and exclusive canonicalization, the signature has a
 * single reference and it names the signed element's {@code ID}, and validation runs with secure
 * validation on.
 */
public final class SamlSignatures {

    private static final String DS = "http://www.w3.org/2000/09/xmldsig#";
    // SAML 2.0 core 5.4.4. AWS rejects any other reference transform as an invalid signature.
    private static final Set<String> ALLOWED_TRANSFORMS = Set.of(
            Transform.ENVELOPED, CanonicalizationMethod.EXCLUSIVE, CanonicalizationMethod.EXCLUSIVE_WITH_COMMENTS);

    private SamlSignatures() {
    }

    /** Why a signature was refused before its value was checked. */
    public enum Problem {
        /** A reference transform outside SAML's profile; {@link Rejected#getMessage()} names it. */
        TRANSFORM,
        /** The signature does not have exactly one reference, naming the signed element's {@code ID}. */
        REFERENCE
    }

    public static final class Rejected extends Exception {
        private final Problem problem;

        Rejected(Problem problem, String detail) {
            super(detail);
            this.problem = problem;
        }

        public Problem problem() {
            return problem;
        }
    }

    /**
     * Whether {@code signature}, a {@code ds:Signature} enveloped in {@code signed}, verifies with
     * {@code key}. Registers {@code signed}'s {@code ID} attribute as its XML ID so the reference
     * resolves to it and to nothing else.
     *
     * @throws Rejected            when the signature uses a transform or a reference SAML does not allow
     * @throws MarshalException    when the signature cannot be read
     * @throws XMLSignatureException when validation cannot run
     */
    public static boolean validates(Element signed, Element signature, PublicKey key)
            throws Rejected, MarshalException, XMLSignatureException {
        // Checked on the DOM before any transform can run, and because unmarshalling some
        // transform parameters fails in the native image.
        Element signedInfo = first(signature, "SignedInfo");
        NodeList transforms = (signedInfo != null ? signedInfo : signature).getElementsByTagNameNS(DS, "Transform");
        for (int i = 0; i < transforms.getLength(); i++) {
            String algorithm = ((Element) transforms.item(i)).getAttribute("Algorithm");
            if (!ALLOWED_TRANSFORMS.contains(algorithm)) {
                throw new Rejected(Problem.TRANSFORM, algorithm);
            }
        }
        if (signed.hasAttribute("ID")) {
            signed.setIdAttribute("ID", true);
        }
        DOMValidateContext context = new DOMValidateContext(key, signature);
        context.setProperty("org.jcp.xml.dsig.secureValidation", Boolean.TRUE);
        XMLSignature xmlSignature = XMLSignatureFactory.getInstance("DOM").unmarshalXMLSignature(context);
        List<?> references = xmlSignature.getSignedInfo().getReferences();
        if (!signed.hasAttribute("ID") || references.size() != 1
                || !(references.get(0) instanceof Reference reference)
                || !("#" + signed.getAttribute("ID")).equals(reference.getURI())) {
            throw new Rejected(Problem.REFERENCE, "the signature does not reference the element it signs");
        }
        return xmlSignature.validate(context);
    }

    private static Element first(Element parent, String localName) {
        for (Node child = parent.getFirstChild(); child != null; child = child.getNextSibling()) {
            if (child instanceof Element element && DS.equals(element.getNamespaceURI())
                    && localName.equals(element.getLocalName())) {
                return element;
            }
        }
        return null;
    }
}
