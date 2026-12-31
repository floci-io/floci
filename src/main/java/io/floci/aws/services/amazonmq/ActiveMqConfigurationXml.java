package io.floci.aws.services.amazonmq;

import io.floci.aws.core.common.XmlBuilder;
import io.floci.aws.core.common.XmlParser;

import javax.xml.XMLConstants;
import javax.xml.stream.XMLStreamConstants;
import javax.xml.stream.XMLStreamException;
import javax.xml.stream.XMLStreamReader;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Objects;
import java.util.regex.Pattern;

/**
 * Writes the XML of an ActiveMQ configuration again as Amazon MQ stores it: without the elements and attributes the
 * developer guide does not permit, each named in a warning, and laid out anew with the comments kept.
 */
final class ActiveMqConfigurationXml {

    /** The document as stored, and what was taken out of it. */
    record Sanitized(String xml, List<Warning> warnings) {
    }

    /** What was taken out: an element, or one attribute of it, which is null for the element itself. */
    record Warning(String elementName, String attributeName, String reason) {
    }

    private static final String DECLARATION = "<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>";
    private static final String ROOT = "broker";
    private static final String INDENT = "  ";
    private static final String MESSAGE_LABEL = "Message: ";
    /** A Spring expression, a placeholder or a reference to another bean: the guide permits static values only. */
    private static final Pattern NOT_STATIC = Pattern.compile("[#$]\\{|^#");
    /** The API reference gives at most 20 warnings. */
    private static final int MAX_WARNINGS = 20;

    private final XMLStreamReader reader;
    private final StringBuilder out = new StringBuilder(DECLARATION);
    private final List<Warning> warnings = new ArrayList<>();
    private final Deque<Boolean> holdsText = new ArrayDeque<>();
    /** The namespace of the root element, which every permitted element shares. */
    private String rootNamespace;
    /** The start tag written last still lacks its end, so an element holding nothing is closed in it. */
    private boolean openTag;

    private ActiveMqConfigurationXml(XMLStreamReader reader) {
        this.reader = reader;
    }

    static Sanitized sanitize(String xml) {
        try {
            XMLStreamReader reader = XmlParser.newStreamReader(xml);
            try {
                return new ActiveMqConfigurationXml(reader).read();
            } finally {
                reader.close();
            }
        } catch (XMLStreamException e) {
            String message = e.getMessage();
            int reason = message.indexOf(MESSAGE_LABEL);
            throw AmazonMqErrors.unparsed(reason < 0 ? message : message.substring(reason + MESSAGE_LABEL.length()));
        }
    }

    private Sanitized read() throws XMLStreamException {
        while (reader.hasNext()) {
            switch (reader.next()) {
                case XMLStreamConstants.START_ELEMENT -> startElement();
                case XMLStreamConstants.END_ELEMENT -> endElement();
                case XMLStreamConstants.CHARACTERS, XMLStreamConstants.CDATA -> text(reader.getText());
                case XMLStreamConstants.COMMENT -> {
                    startLine();
                    out.append("<!--").append(reader.getText()).append("-->");
                }
                default -> {
                    // Processing instructions, and the white space and document type around the root, are not kept.
                }
            }
        }
        List<Warning> first = warnings.subList(0, Math.min(warnings.size(), MAX_WARNINGS));
        return new Sanitized(out.append('\n').toString(), List.copyOf(first));
    }

    private void startElement() throws XMLStreamException {
        String name = reader.getLocalName();
        if (holdsText.isEmpty() && !ROOT.equals(name)) {
            throw AmazonMqErrors.unparsed("the root element is [" + name + "], not [" + ROOT + "]");
        }
        String namespace = reader.getNamespaceURI();
        if (holdsText.isEmpty()) {
            rootNamespace = namespace;
        }
        if (!Objects.equals(rootNamespace, namespace) || !ConfigurationRules.permitsElement(name)) {
            warnings.add(new Warning(name, null, "DISALLOWED_ELEMENT_REMOVED"));
            skipElement();
            return;
        }
        startLine();
        out.append('<').append(qualified(reader.getPrefix(), name));
        for (int i = 0; i < reader.getNamespaceCount(); i++) {
            String prefix = reader.getNamespacePrefix(i);
            attribute(prefix == null || prefix.isEmpty() ? "xmlns" : "xmlns:" + prefix, reader.getNamespaceURI(i));
        }
        for (int i = 0; i < reader.getAttributeCount(); i++) {
            String attribute = reader.getAttributeLocalName(i);
            String prefix = reader.getAttributePrefix(i);
            String value = reader.getAttributeValue(i);
            // The guide permits attributes of the elements' own; those of XML Schema only say how to read the document.
            boolean permitted = prefix == null || prefix.isEmpty()
                    ? ConfigurationRules.permitsAttribute(name, attribute)
                    : XMLConstants.W3C_XML_SCHEMA_INSTANCE_NS_URI.equals(reader.getAttributeNamespace(i));
            if (!permitted) {
                warnings.add(new Warning(name, attribute, "DISALLOWED_ATTRIBUTE_REMOVED"));
            } else if (NOT_STATIC.matcher(value).find()) {
                warnings.add(new Warning(name, attribute, "INVALID_ATTRIBUTE_VALUE_REMOVED"));
            } else {
                attribute(qualified(prefix, attribute), value);
            }
        }
        openTag = true;
        holdsText.push(false);
    }

    private void endElement() {
        boolean text = holdsText.pop();
        if (openTag) {
            out.append("/>");
            openTag = false;
            return;
        }
        if (!text) {
            out.append('\n').append(INDENT.repeat(holdsText.size()));
        }
        out.append("</").append(qualified(reader.getPrefix(), reader.getLocalName())).append('>');
    }

    private void text(String text) {
        if (text.isBlank() || holdsText.isEmpty()) {
            return;
        }
        closeStartTag();
        holdsText.pop();
        holdsText.push(true);
        out.append(XmlBuilder.escape(text));
    }

    /** Puts what comes next on a line of its own, except inside an element holding text, whose text stays as it is. */
    private void startLine() {
        closeStartTag();
        if (holdsText.isEmpty() || !holdsText.peek()) {
            out.append('\n').append(INDENT.repeat(holdsText.size()));
        }
    }

    private void closeStartTag() {
        if (openTag) {
            out.append('>');
            openTag = false;
        }
    }

    private void skipElement() throws XMLStreamException {
        int depth = 1;
        while (depth > 0) {
            int event = reader.next();
            if (event == XMLStreamConstants.START_ELEMENT) {
                depth++;
            } else if (event == XMLStreamConstants.END_ELEMENT) {
                depth--;
            }
        }
    }

    private void attribute(String name, String value) {
        out.append(' ').append(name).append("=\"").append(XmlBuilder.escape(value)).append('"');
    }

    private static String qualified(String prefix, String name) {
        return prefix == null || prefix.isEmpty() ? name : prefix + ":" + name;
    }
}
