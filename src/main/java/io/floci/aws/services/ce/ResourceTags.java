package io.floci.aws.services.ce;

import io.floci.aws.core.common.AwsException;
import tools.jackson.databind.JsonNode;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.regex.Pattern;

/** The {@code ResourceTags} of a Cost Explorer request, for an anomaly monitor, a subscription or a cost category. */
final class ResourceTags {

    static final int MAX_KEY_LENGTH = 128;

    private static final Pattern TEXT = Pattern.compile("[\\p{L}\\p{Z}\\p{N}_.:/=+\\-@]*");

    private ResourceTags() {
    }

    /** The tags of {@code request}, none when it names none and they are not {@code required}. */
    static Map<String, String> read(JsonNode request, boolean required) {
        Map<String, String> tags = new LinkedHashMap<>();
        if (!required && !CostAnomalyService.present(request, "ResourceTags")) {
            return tags;
        }
        JsonNode input = request.path("ResourceTags");
        if (!input.isArray() || input.size() > 200) {
            throw CostAnomalyService.invalid("ResourceTags must be an array of at most 200 tags.");
        }
        for (JsonNode tag : input) {
            String key = key(CostAnomalyService.text(tag, "Key", MAX_KEY_LENGTH));
            String value = stripped(CostAnomalyService.text(tag, "Value", 256), false);
            if (tags.putIfAbsent(key, value) != null) {
                throw CostAnomalyService.invalid("Each resource tag key must be unique.");
            }
        }
        checkCount(tags);
        return tags;
    }

    static String key(String text) {
        return stripped(text, true);
    }

    static void checkCount(Map<String, String> tags) {
        if (tags.size() > 50) {
            throw new AwsException("TooManyTagsException", "A resource may have at most 50 user tags.", 400);
        }
    }

    private static String stripped(String text, boolean key) {
        String stripped = text.strip();
        if (!TEXT.matcher(stripped).matches()
                || (key && (stripped.isEmpty() || stripped.regionMatches(true, 0, "aws:", 0, 4)))) {
            throw CostAnomalyService.invalid(
                    "Resource tags must use valid characters and must not use reserved AWS keys.");
        }
        return stripped;
    }
}
