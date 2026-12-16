package io.floci.aws.testutil;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.stream.Collectors;

/** Tag sets as an {@code x-amz-tagging} header spells them, "key1=value1&key2=value2", for tests. */
public final class UrlEncodedTagSets {

    private UrlEncodedTagSets() {
    }

    /** The tags {@code first} gives, then {@code count} more, {@code k0=v0} through {@code k<count-1>=v<count-1>}. */
    public static Map<String, String> numbered(Map<String, String> first, int count) {
        Map<String, String> tags = new LinkedHashMap<>(first);
        for (int i = 0; i < count; i++) {
            tags.put("k" + i, "v" + i);
        }
        return tags;
    }

    /** {@link #numbered(Map, int)} with no tags before the numbered ones. */
    public static Map<String, String> numbered(int count) {
        return numbered(Map.of(), count);
    }

    /** The tags as a header spells them, in their order, each key and value as it stands. */
    public static String header(Map<String, String> tags) {
        return tags.entrySet().stream().map(tag -> tag.getKey() + "=" + tag.getValue())
                .collect(Collectors.joining("&"));
    }
}
