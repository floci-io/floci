package io.floci.aws.core.common;

import io.floci.core.xml.XmlParser;

/** Checks on the XML body of a request as a whole, before any element of it is read. */
public final class XmlBodies {

    private XmlBodies() {
    }

    /**
     * Whether {@code body} holds something other than one well-formed document, such as a document cut off partway.
     * The {@link XmlParser} extraction methods keep what they read before a parse error, so a handler that acts on
     * them refuses such a body first. An absent or blank body is not malformed; it is the handler's to judge.
     */
    public static boolean isMalformed(String body) {
        // rootElementName reads the whole document without building its tree, so nesting costs no stack.
        return body != null && !body.isBlank() && XmlParser.rootElementName(body) == null;
    }
}
