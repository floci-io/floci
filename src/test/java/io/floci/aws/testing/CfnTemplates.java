package io.floci.aws.testing;

import java.util.Map;
import java.util.stream.Collectors;

/** Fragments of the JSON templates the CloudFormation tests deploy. */
public final class CfnTemplates {

    private CfnTemplates() {
    }

    /** A {@code Tags} property with two tags, without a comma on either side. */
    public static String tags(String firstKey, String firstValue, String secondKey, String secondValue) {
        return """
                "Tags": [{"Key": "%s", "Value": "%s"}, {"Key": "%s", "Value": "%s"}]"""
                .formatted(firstKey, firstValue, secondKey, secondValue);
    }

    /** A {@code Tags} property that follows another one, with its leading comma, or nothing when there are no tags. */
    public static String followingTags(Map<String, String> tags) {
        return tags.isEmpty() ? "" : tags.entrySet().stream()
                .map(tag -> "{\"Key\": \"%s\", \"Value\": \"%s\"}".formatted(tag.getKey(), tag.getValue()))
                .collect(Collectors.joining(", ", ", \"Tags\": [", "]"));
    }
}
