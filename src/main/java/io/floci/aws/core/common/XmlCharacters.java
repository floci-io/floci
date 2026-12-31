package io.floci.aws.core.common;

/** The XML 1.0 character set, which SQS and SNS allow in message bodies and attribute values. */
public final class XmlCharacters {

    public static final String ALLOWED = "#x9 | #xA | #xD | [#x20-#xD7FF] | [#xE000-#xFFFD] | [#x10000-#x10FFFF]";

    private XmlCharacters() {
    }

    /** The first code point of {@code text} outside {@link #ALLOWED}, or -1 when there is none. */
    public static int firstDisallowed(String text) {
        for (int i = 0; i < text.length(); ) {
            int c = text.codePointAt(i);
            if (!allowed(c)) {
                return c;
            }
            i += Character.charCount(c);
        }
        return -1;
    }

    private static boolean allowed(int c) {
        return c == 0x9 || c == 0xA || c == 0xD
                || 0x20 <= c && c <= 0xD7FF
                || 0xE000 <= c && c <= 0xFFFD
                || 0x10000 <= c;
    }
}
