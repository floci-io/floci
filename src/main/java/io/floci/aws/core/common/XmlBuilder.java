package io.floci.aws.core.common;

/**
 * Fluent, allocation-efficient XML builder backed by a plain {@link StringBuilder}.
 *
 * <p>All content written via {@link #elem} and {@link #start} is automatically escaped.
 * Pre-built XML fragments can be injected without re-escaping via {@link #raw}.
 *
 * <pre>{@code
 * String xml = new XmlBuilder()
 *     .start("CreateQueueResponse")
 *       .start("CreateQueueResult")
 *         .elem("QueueUrl", queue.getQueueUrl())
 *       .end("CreateQueueResult")
 *       .raw(AwsQueryResponse.responseMetadata())
 *     .end("CreateQueueResponse")
 *     .build();
 * }</pre>
 *
 * <p>Shared code: floci-core has this class too. Replace this copy once {@code floci-core.version} includes it, see
 * <a href="https://github.com/floci-io/floci/issues/12918">#12918</a>.
 */
public final class XmlBuilder {

    private final StringBuilder sb;

    public XmlBuilder() {
        this.sb = new StringBuilder();
    }

    public XmlBuilder(int expectedLength) {
        this.sb = new StringBuilder(expectedLength);
    }

    /** Opens {@code <element xmlns="xmlns">}. Omits the xmlns attribute when {@code xmlns} is null. */
    public XmlBuilder start(String element, String xmlns) {
        sb.append('<').append(element);
        if (xmlns != null) {
            sb.append(" xmlns=\"").append(xmlns).append('"');
        }
        sb.append('>');
        return this;
    }

    /** Opens {@code <element>} without a namespace. */
    public XmlBuilder start(String element) {
        return start(element, null);
    }

    /** Appends {@code </element>}. */
    public XmlBuilder end(String element) {
        sb.append("</").append(element).append('>');
        return this;
    }

    /**
     * Appends {@code <name>escapedValue</name>}.
     * Skips the element entirely when {@code value} is {@code null}.
     */
    public XmlBuilder elem(String name, String value) {
        if (value == null) {
            return this;
        }
        sb.append('<').append(name).append('>');
        appendEscaped(sb, value, 0);
        sb.append("</").append(name).append('>');
        return this;
    }

    /** Convenience overload — converts {@code long} to string. */
    public XmlBuilder elem(String name, long value) {
        sb.append('<').append(name).append('>').append(value).append("</").append(name).append('>');
        return this;
    }

    /** Convenience overload — converts {@code boolean} to string. */
    public XmlBuilder elem(String name, boolean value) {
        sb.append('<').append(name).append('>').append(value).append("</").append(name).append('>');
        return this;
    }

    /**
     * Appends a pre-built XML fragment verbatim, without escaping.
     * The caller is responsible for correctness of the fragment.
     */
    public XmlBuilder raw(String fragment) {
        if (fragment != null) {
            sb.append(fragment);
        }
        return this;
    }

    /** Returns the accumulated XML string. */
    public String build() {
        return sb.toString();
    }

    /**
     * Escapes the five XML special characters: {@code & < > " '}, and a carriage return as
     * {@code &#13;}, which an XML parser would otherwise read back as a line feed.
     * Returns an empty string for null or empty input.
     */
    public static String escape(String s) {
        if (s == null || s.isEmpty()) {
            return "";
        }
        int len = s.length();
        for (int i = 0; i < len; i++) {
            if (replacement(s.charAt(i)) != null) {
                StringBuilder out = new StringBuilder(len + 16);
                out.append(s, 0, i);
                appendEscaped(out, s, i);
                return out.toString();
            }
        }
        return s;
    }

    /**
     * {@code s} with each character an XML 1.0 document cannot carry ({@link #isForbiddenAt}) replaced by U+FFFD, for
     * a value a client wrote that may carry one, such as a metric label. Null stays null.
     */
    public static String cleaned(String s) {
        if (s == null) {
            return null;
        }
        StringBuilder out = null;
        for (int i = 0; i < s.length(); i++) {
            boolean forbidden = isForbiddenAt(s, i);
            if (forbidden && out == null) {
                out = new StringBuilder(s.length());
                out.append(s, 0, i);
            }
            if (out != null) {
                out.append(forbidden ? '\uFFFD' : s.charAt(i));
            }
        }
        return out == null ? s : out.toString();
    }

    /**
     * Whether the character at {@code index} cannot appear in an XML 1.0 document, escaped or not:
     * a control character other than tab, line feed and carriage return, U+FFFE, U+FFFF, or a
     * surrogate without its pair. {@link #escape} leaves these as they are, so a value that may
     * carry one is cleaned before it is written.
     */
    public static boolean isForbiddenAt(String s, int index) {
        char c = s.charAt(index);
        if (Character.isHighSurrogate(c)) {
            return index + 1 == s.length() || !Character.isLowSurrogate(s.charAt(index + 1));
        }
        if (Character.isLowSurrogate(c)) {
            return index == 0 || !Character.isHighSurrogate(s.charAt(index - 1));
        }
        return (c < ' ' && c != '\t' && c != '\n' && c != '\r') || c == '\uFFFE' || c == '\uFFFF';
    }

    /** Appends {@code s} from {@code from} with the XML special characters replaced, in runs. */
    private static void appendEscaped(StringBuilder out, String s, int from) {
        int len = s.length();
        int runStart = from;
        for (int i = from; i < len; i++) {
            String replacement = replacement(s.charAt(i));
            if (replacement != null) {
                out.append(s, runStart, i).append(replacement);
                runStart = i + 1;
            }
        }
        out.append(s, runStart, len);
    }

    private static String replacement(char c) {
        return switch (c) {
            case '&'  -> "&amp;";
            case '<'  -> "&lt;";
            case '>'  -> "&gt;";
            case '"'  -> "&quot;";
            case '\'' -> "&apos;";
            case '\r' -> "&#13;";
            default   -> null;
        };
    }
}
