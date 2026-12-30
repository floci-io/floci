package io.floci.aws.testing;

import java.util.LinkedHashMap;
import java.util.Map;

public final class TagFixtures {

    private TagFixtures() {
    }

    public static Map<String, String> numberedTags(int from, int toExclusive) {
        return numberedTags(from, toExclusive, "key", "value");
    }

    public static Map<String, String> numberedTags(int from, int toExclusive, String keyPrefix, String valueFormat) {
        Map<String, String> tags = new LinkedHashMap<>();
        for (int i = from; i < toExclusive; i++) {
            tags.put(keyPrefix + i, valueFormat.formatted(i));
        }
        return tags;
    }
}
