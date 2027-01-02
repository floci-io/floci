package io.floci.aws.testing;

/** Request bodies made from a whole XML document. */
public final class XmlTestBodies {

    private XmlTestBodies() {
    }

    /** {@code xml} without its last closing tag, as when a request body is cut off partway. */
    public static String cutOff(String xml) {
        return xml.substring(0, xml.lastIndexOf("</"));
    }
}
