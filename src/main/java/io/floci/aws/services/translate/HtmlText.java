package io.floci.aws.services.translate;

import java.util.Locale;
import java.util.Set;
import java.util.function.UnaryOperator;

/**
 * The text of an HTML document that a translation may change. Tags with their attributes, comments, scripts and styles
 * stay as they are, and so does all an element marked {@code translate="no"} holds.
 */
final class HtmlText {

    /** Elements whose content is not markup, up to their end tag. */
    private static final Set<String> RAW = Set.of("script", "style");
    /** Elements that have no content and no end tag. */
    private static final Set<String> VOID = Set.of("area", "base", "br", "col", "embed", "hr", "img", "input", "link",
            "meta", "source", "track", "wbr");

    private final String html;
    private final UnaryOperator<String> change;
    private final StringBuilder result = new StringBuilder();
    private int at;
    /** The element marked as not to be translated that {@link #at} is in, and how many of its name are open. */
    private String kept;
    private int open;

    private HtmlText(String html, UnaryOperator<String> change) {
        this.html = html;
        this.change = change;
    }

    /** The document with {@code change} applied to each run of its text; what that returns is written as it is. */
    static String replaced(String html, UnaryOperator<String> change) {
        return new HtmlText(html, change).run();
    }

    private String run() {
        int text = 0;
        while (at < html.length()) {
            if (html.charAt(at) != '<' || !opensMarkup(at + 1)) {
                at++;
                continue;
            }
            writeText(text);
            int markup = at;
            readMarkup();
            result.append(html, markup, at);
            text = at;
        }
        writeText(text);
        return result.toString();
    }

    private void writeText(int from) {
        String text = html.substring(from, at);
        result.append(kept == null && !text.isEmpty() ? change.apply(text) : text);
    }

    private boolean opensMarkup(int index) {
        if (index < html.length() && html.charAt(index) == '/') {
            return isLetter(index + 1);
        }
        return isLetter(index) || index < html.length() && (html.charAt(index) == '!' || html.charAt(index) == '?');
    }

    private boolean isLetter(int index) {
        return index < html.length() && (html.charAt(index) | 0x20) >= 'a'
                && (html.charAt(index) | 0x20) <= 'z';
    }

    private void readMarkup() {
        if (html.startsWith("<!--", at)) {
            skipPast("-->", at + 4);
        } else if (html.charAt(at + 1) == '!' || html.charAt(at + 1) == '?') {
            skipPast(">", at + 2);
        } else if (html.charAt(at + 1) == '/') {
            at += 2;
            String name = readName();
            skipPast(">", at);
            if (name.equals(kept) && --open == 0) {
                kept = null;
            }
        } else {
            at++;
            readStartTag();
        }
    }

    private void readStartTag() {
        String name = readName();
        boolean translated = true;
        while (at < html.length() && html.charAt(at) != '>') {
            if (Character.isWhitespace(html.charAt(at)) || html.charAt(at) == '/') {
                at++;
                continue;
            }
            String attribute = readName();
            skipSpaces();
            String value = "";
            if (at < html.length() && html.charAt(at) == '=') {
                at++;
                skipSpaces();
                value = readValue();
            }
            if (attribute.equals("translate") && value.equalsIgnoreCase("no")) {
                translated = false;
            }
        }
        at = Math.min(at + 1, html.length());
        if (RAW.contains(name)) {
            skipToEndTag(name);
        } else if (name.equals(kept)) {
            open++;
        } else if (kept == null && !translated && !VOID.contains(name)) {
            kept = name;
            open = 1;
        }
    }

    /** The lower-case name of a tag or an attribute at {@link #at}, which has at least one character. */
    private String readName() {
        int start = at++;
        while (at < html.length() && !Character.isWhitespace(html.charAt(at)) && "/>=".indexOf(html.charAt(at)) < 0) {
            at++;
        }
        return html.substring(start, at).toLowerCase(Locale.ROOT);
    }

    private String readValue() {
        if (at == html.length()) {
            return "";
        }
        char quote = html.charAt(at);
        if (quote == '"' || quote == '\'') {
            int start = at + 1;
            skipPast(String.valueOf(quote), start);
            return html.substring(start, Math.max(start, at - 1));
        }
        int start = at;
        while (at < html.length() && !Character.isWhitespace(html.charAt(at)) && html.charAt(at) != '>') {
            at++;
        }
        return html.substring(start, at);
    }

    private void skipSpaces() {
        while (at < html.length() && Character.isWhitespace(html.charAt(at))) {
            at++;
        }
    }

    private void skipToEndTag(String name) {
        String end = "</" + name;
        while (at < html.length() && !html.regionMatches(true, at, end, 0, end.length())) {
            at++;
        }
    }

    /** Moves past the next {@code end} at or after {@code from}, or to the end of the document without one. */
    private void skipPast(String end, int from) {
        int found = html.indexOf(end, from);
        at = found < 0 ? html.length() : found + end.length();
    }
}
