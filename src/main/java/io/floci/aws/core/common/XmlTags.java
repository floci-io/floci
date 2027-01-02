package io.floci.aws.core.common;

import io.floci.core.xml.XmlParser;

import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** The final tag map attached by an XML tagging request. */
public final class XmlTags {

    private XmlTags() {
    }

    public static Map<String, String> parse(String body, String element, String keyMember, String valueMember) {
        Map<String, String> tags = new LinkedHashMap<>();
        for (Map<String, String> group : XmlParser.extractGroups(body, element)) {
            String key = group.get(keyMember);
            if (key == null || key.isEmpty()) {
                throw new AwsException("InvalidTagging", "Tag Key must not be empty.", 400);
            }
            tags.put(key, group.getOrDefault(valueMember, ""));
        }
        return tags;
    }

    /**
     * Refuses a body whose tags name a key twice, reading them as {@link #parse} does. A tag with no key is left for
     * {@link #parse} to refuse.
     */
    public static void requireDistinctKeys(String body, String element, String keyMember) {
        Set<String> keys = new HashSet<>();
        for (Map<String, String> group : XmlParser.extractGroups(body, element)) {
            String key = group.get(keyMember);
            if (key != null && !key.isEmpty() && !keys.add(key)) {
                throw new AwsException("InvalidTag", "Cannot provide multiple Tags with the same key", 400);
            }
        }
    }

    /**
     * As {@link #parse}, for the tags at {@code path} alone: the elements it names below the document element, joined
     * by dots ({@code Tags.member}), so an element of the same name elsewhere in the body is no tag. None when the body
     * is empty or does not parse.
     */
    public static Map<String, String> parseAt(String body, String path, String keyMember, String valueMember) {
        Map<String, String> tags = new LinkedHashMap<>();
        XmlParser.XmlElement root = XmlParser.parseDocumentElementTree(body);
        if (root == null) {
            return tags;
        }
        List<XmlParser.XmlElement> level = List.of(root);
        for (String name : path.split("\\.")) {
            level = level.stream().flatMap(element -> element.children().stream())
                    .filter(child -> name.equals(child.name())).toList();
        }
        for (XmlParser.XmlElement tag : level) {
            String key = leaf(tag, keyMember);
            if (key == null || key.isEmpty()) {
                throw new AwsException("InvalidTagging", "Tag Key must not be empty.", 400);
            }
            String value = leaf(tag, valueMember);
            tags.put(key, value == null ? "" : value);
        }
        return tags;
    }

    /** The text of the element's last child of that name holding text alone, as {@link #parse} reads a group. */
    private static String leaf(XmlParser.XmlElement element, String name) {
        String text = null;
        for (XmlParser.XmlElement child : element.children()) {
            if (name.equals(child.name()) && child.children().isEmpty()) {
                text = child.rawText();
            }
        }
        return text;
    }
}
