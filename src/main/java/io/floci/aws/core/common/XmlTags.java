package io.floci.aws.core.common;

import java.util.LinkedHashMap;
import java.util.Map;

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
}
