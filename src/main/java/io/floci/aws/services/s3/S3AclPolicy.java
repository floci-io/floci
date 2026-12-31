package io.floci.aws.services.s3;

import io.floci.aws.core.common.XmlBuilder;
import io.floci.aws.core.common.XmlParser;
import io.floci.aws.services.iam.IamAuthorizedActions;
import io.floci.aws.services.iam.PublicAccessTrustedKeys;
import org.jboss.logging.Logger;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;
import org.xml.sax.ErrorHandler;
import org.xml.sax.InputSource;
import org.xml.sax.SAXException;
import org.xml.sax.SAXParseException;

import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilder;
import javax.xml.parsers.DocumentBuilderFactory;
import javax.xml.parsers.ParserConfigurationException;
import java.io.IOException;
import java.io.StringReader;
import java.util.ArrayList;
import java.util.List;

record S3AclPolicy(List<S3AclPolicy.Grant> grants) {

    private static final Logger LOG = Logger.getLogger(S3AclPolicy.class);
    private static final String SERVICE = "s3";

    /**
     * The ACL document {@code acl} with each grant to the AllUsers or AuthenticatedUsers predefined groups left out, as
     * S3 enforces it while it ignores public ACLs; the document as it is when it grants them nothing, or when it does
     * not parse, which {@link S3AclPublicAccessEvaluator#aclIsPublic} reads as granting them nothing too.
     */
    static String withoutPublicGroupGrants(String acl) {
        if (acl == null || acl.isBlank()) {
            return acl;
        }
        Document document;
        try {
            document = XmlParser.parseDocument(acl);
        } catch (Exception e) {
            LOG.debugv(e, "Failed to parse S3 ACL for its effective permissions");
            return acl;
        }
        Element accessControlList = accessControlList(document);
        List<Element> grants = accessControlList == null ? List.of() : grantElements(accessControlList);
        if (grants.stream().noneMatch(grant -> parseGrant(grant).grantsToPublicGroup())) {
            return acl;
        }
        Element accessControlPolicy = document.getDocumentElement();
        String namespace = accessControlPolicy.getNamespaceURI();
        XmlBuilder xml = new XmlBuilder()
                .start("AccessControlPolicy", namespace == null ? null : XmlBuilder.escape(namespace));
        Element owner = firstChildElement(accessControlPolicy, "Owner");
        if (owner != null) {
            writeLeaves(xml.start("Owner"), owner).end("Owner");
        }
        xml.start("AccessControlList");
        for (Element grant : grants) {
            if (!parseGrant(grant).grantsToPublicGroup()) {
                writeGrant(xml, grant);
            }
        }
        return xml.end("AccessControlList").end("AccessControlPolicy").build();
    }

    private static void writeGrant(XmlBuilder xml, Element grant) {
        xml.start("Grant");
        Element grantee = firstChildElement(grant, "Grantee");
        if (grantee != null) {
            String type = grantee.getAttributeNS(XMLConstants.W3C_XML_SCHEMA_INSTANCE_NS_URI, "type");
            xml.raw("<Grantee xmlns:xsi=\"" + XMLConstants.W3C_XML_SCHEMA_INSTANCE_NS_URI + "\""
                    + (type.isEmpty() ? "" : " xsi:type=\"" + XmlBuilder.escape(type) + "\"") + ">");
            writeLeaves(xml, grantee).raw("</Grantee>");
        }
        xml.elem("Permission", childText(grant, "Permission")).end("Grant");
    }

    /** Writes each child element of {@code parent} as a leaf holding its text, as the ACL's owner and grantees are. */
    private static XmlBuilder writeLeaves(XmlBuilder xml, Element parent) {
        for (Element child : childElements(parent)) {
            xml.elem(child.getLocalName(), normalizedText(child));
        }
        return xml;
    }

    static S3AclPolicy parse(String acl) throws AclParseException {
        try {
            return fromDocument(parseXml(acl));
        } catch (ParserConfigurationException | SAXException | IOException e) {
            throw new AclParseException(e);
        }
    }

    private static Document parseXml(String acl) throws ParserConfigurationException, SAXException, IOException {
        DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
        factory.setNamespaceAware(true);
        factory.setExpandEntityReferences(false);
        factory.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
        factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
        factory.setFeature("http://xml.org/sax/features/external-general-entities", false);
        factory.setFeature("http://xml.org/sax/features/external-parameter-entities", false);

        DocumentBuilder builder = factory.newDocumentBuilder();
        builder.setErrorHandler(new SilentThrowingErrorHandler());
        return builder.parse(new InputSource(new StringReader(acl)));
    }

    private static S3AclPolicy fromDocument(Document document) {
        Element accessControlList = accessControlList(document);
        if (accessControlList == null) {
            return new S3AclPolicy(List.of());
        }
        return new S3AclPolicy(grantElements(accessControlList).stream().map(S3AclPolicy::parseGrant).toList());
    }

    private static Element accessControlList(Document document) {
        Element accessControlPolicy = document.getDocumentElement();
        if (accessControlPolicy == null || !"AccessControlPolicy".equals(accessControlPolicy.getLocalName())) {
            return null;
        }
        return firstChildElement(accessControlPolicy, "AccessControlList");
    }

    private static List<Element> grantElements(Element accessControlList) {
        return childElements(accessControlList).stream()
                .filter(element -> "Grant".equals(element.getLocalName()))
                .toList();
    }

    private static List<Element> childElements(Element parent) {
        NodeList children = parent.getChildNodes();
        List<Element> elements = new ArrayList<>();
        for (int index = 0; index < children.getLength(); index++) {
            if (children.item(index) instanceof Element element) {
                elements.add(element);
            }
        }
        return elements;
    }

    static final class AclParseException extends Exception {
        AclParseException(Throwable cause) {
            super("Failed to parse S3 ACL", cause);
        }
    }

    private static Grant parseGrant(Element grantElement) {
        Element granteeElement = firstChildElement(grantElement, "Grantee");
        String uri = granteeElement != null ? descendantText(granteeElement, "URI") : null;
        String id = granteeElement != null ? descendantText(granteeElement, "ID") : null;
        String permissionText = childText(grantElement, "Permission");
        return new Grant(new Grantee(uri, id), Permission.fromXml(permissionText));
    }

    private static Element firstChildElement(Element parent, String localName) {
        NodeList children = parent.getChildNodes();
        for (int index = 0; index < children.getLength(); index++) {
            Node child = children.item(index);
            if (child instanceof Element element && localName.equals(element.getLocalName())) {
                return element;
            }
        }
        return null;
    }

    private static String childText(Element parent, String localName) {
        Element child = firstChildElement(parent, localName);
        return child != null ? normalizedText(child) : null;
    }

    private static String descendantText(Element parent, String localName) {
        NodeList nodes = parent.getElementsByTagNameNS("*", localName);
        if (nodes.getLength() == 0) {
            return null;
        }
        return normalizedText(nodes.item(0));
    }

    private static String normalizedText(Node node) {
        String text = node.getTextContent();
        return text != null ? text.trim() : null;
    }

    record Grant(Grantee grantee, Permission permission) {
        /**
         * Whether this grant's permission, granted on a bucket ({@code onBucket}) or on an object, admits
         * {@code action}, as the S3 user guide's ACL overview maps the permission to access policy permissions
         * ({@link IamAuthorizedActions#aclGrantAdmits}).
         */
        boolean admits(boolean onBucket, String action) {
            return IamAuthorizedActions.aclGrantAdmits(permission.name(), onBucket, action);
        }

        /**
         * Block Public Access calls an ACL public when it grants any permission to a predefined group the generated
         * table names ({@link Grantee#isPublicGroup}), which is broader than the read and write grants anonymous
         * authorization consults.
         */
        boolean grantsToPublicGroup() {
            return grantee.isPublicGroup();
        }
    }

    record Grantee(String uri, String id) {
        /**
         * Whether the grantee is a predefined group a grant to which admits an unsigned request, as the generated table
         * gives them from the S3 user guide's ACL overview (the All Users group's "The requests can be signed
         * (authenticated) or unsigned (anonymous)").
         */
        boolean admitsUnsigned() {
            return IamAuthorizedActions.aclGroupAdmitsUnsigned(uri);
        }

        /**
         * Whether the grantee is a predefined group a grant to which makes an ACL public, as the generated
         * {@code aws/public-access-trusted-keys.json} gives them from the S3 user guide ("Amazon S3 considers a bucket
         * or object ACL public if it grants any permissions to members of the predefined AllUsers or
         * AuthenticatedUsers groups") and the URI its list of predefined groups gives each.
         */
        boolean isPublicGroup() {
            return uri != null && PublicAccessTrustedKeys.publicAclGranteesOf(SERVICE).contains(uri);
        }

        boolean isCanonicalUser(String canonicalUserId) {
            return canonicalUserId != null && canonicalUserId.equals(id);
        }
    }

    enum Permission {
        READ,
        WRITE,
        READ_ACP,
        WRITE_ACP,
        FULL_CONTROL,
        UNKNOWN;

        static Permission fromXml(String value) {
            if (value == null || value.isBlank()) {
                return UNKNOWN;
            }
            try {
                return Permission.valueOf(value.trim());
            } catch (IllegalArgumentException e) {
                return UNKNOWN;
            }
        }
    }

    private static final class SilentThrowingErrorHandler implements ErrorHandler {
        @Override
        public void warning(SAXParseException exception) {
        }

        @Override
        public void error(SAXParseException exception) {
            LOG.debugv(exception, "Recoverable S3 ACL XML parse error");
        }

        @Override
        public void fatalError(SAXParseException exception) throws SAXException {
            throw exception;
        }
    }
}
