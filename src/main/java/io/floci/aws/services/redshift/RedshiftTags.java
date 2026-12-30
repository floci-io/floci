package io.floci.aws.services.redshift;

import io.floci.aws.core.common.AwsException;

import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.BiPredicate;

/** Tag validation and matching shared by Redshift resources. */
final class RedshiftTags {

    private static final int MAX_TAGS = 50;
    private static final int MAX_KEY_LENGTH = 128;
    private static final int MAX_VALUE_LENGTH = 256;

    private RedshiftTags() {
    }

    /**
     * Both filters must match the same tag. A null or empty list leaves that filter unrestricted,
     * while a blank entry in {@code values} matches only that exact value.
     */
    static BiPredicate<String, String> filter(List<String> keys, List<String> values) {
        return (key, value) -> (keys == null || keys.isEmpty() || keys.contains(key))
                && (values == null || values.isEmpty() || values.contains(value));
    }

    static void validate(Map<String, String> tags) {
        if (tags == null) {
            return;
        }
        if (tags.size() > MAX_TAGS) {
            throw new AwsException("TagLimitExceededFault", "You have exceeded the number of tags allowed.", 400);
        }
        for (Map.Entry<String, String> tag : tags.entrySet()) {
            String key = tag.getKey();
            String value = tag.getValue();
            if (key == null || key.isBlank() || key.length() > MAX_KEY_LENGTH
                    || key.toLowerCase(Locale.ROOT).startsWith("aws:")
                    || value == null || value.length() > MAX_VALUE_LENGTH) {
                throw new AwsException("InvalidTagFault", "The tag is invalid.", 400);
            }
        }
    }
}
