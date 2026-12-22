package io.floci.aws.core.common;

import java.net.URLDecoder;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * A tag set sent as a URL-encoded query string, {@code k=v&k=v}, in an {@code x-amz-tagging} header: S3 takes an
 * object's tags so ("The tag-set must be encoded as URL Query parameters."), and IoT a topic rule's ("For URI Request
 * parameters use format: ...key1=value1&key2=value2..."). The handlers apply the tags {@link #pairs} reads, and IAM
 * checks the same ones ({@link TagOnCreate}), so the tags checked are the tags stored; S3's own limits on an object's
 * tags are its handler's ({@link #parse}).
 */
public final class UrlEncodedTags {

    private static final int MAX_TAGS = 10;
    private static final int MAX_BYTES = 8 * 1024;

    private UrlEncodedTags() {
    }

    /**
     * An object's tags as S3 takes them: {@link #pairs}, a value over 8 KB refused as {@code InvalidArgument} and more
     * than 10 tags as {@code BadRequest}.
     *
     * <p>Note: these error codes match real-AWS S3 behavior observed in practice but are not in the S3 Smithy service
     * model.
     */
    public static Map<String, String> parse(String value) {
        if (value != null && value.getBytes(StandardCharsets.UTF_8).length > MAX_BYTES) {
            throw new AwsException("InvalidArgument", "The x-amz-tagging header exceeds the 8 KB limit.", 400);
        }
        return requireWithinLimit(pairs(value));
    }

    /** Refuses more than 10 tags as {@code BadRequest}; the tags otherwise. */
    public static Map<String, String> requireWithinLimit(Map<String, String> tags) {
        if (tags.size() > MAX_TAGS) {
            throw new AwsException("BadRequest", "Object tags cannot be greater than " + MAX_TAGS, 400);
        }
        return tags;
    }

    /** The tags as the query string {@link #pairs} reads, each key and value percent-encoded. */
    public static String encode(Map<String, String> tags) {
        return tags.entrySet().stream()
                .map(tag -> URLEncoder.encode(tag.getKey(), StandardCharsets.UTF_8) + "="
                        + URLEncoder.encode(tag.getValue(), StandardCharsets.UTF_8))
                .collect(Collectors.joining("&"));
    }

    /**
     * The tags of {@code value}, in the order it gives them; empty for null or empty input. A pair with no {@code =},
     * an empty key, a key given twice or an undecodable escape is refused as {@code InvalidArgument}.
     */
    public static Map<String, String> pairs(String value) {
        if (value == null || value.isEmpty()) {
            return Map.of();
        }
        Map<String, String> tags = new LinkedHashMap<>();
        for (String pair : value.split("&")) {
            if (pair.isEmpty()) {
                continue;
            }
            int eq = pair.indexOf('=');
            if (eq < 0) {
                throw new AwsException("InvalidArgument",
                        "The x-amz-tagging header is malformed: missing '=' in pair.", 400);
            }
            if (eq == 0) {
                throw new AwsException("InvalidArgument", "The x-amz-tagging header is malformed: empty tag key.", 400);
            }
            String key = decode(pair.substring(0, eq));
            if (tags.put(key, decode(pair.substring(eq + 1))) != null) {
                throw new AwsException("InvalidArgument",
                        "The x-amz-tagging header contains duplicate tag key: " + key, 400);
            }
        }
        return tags;
    }

    /**
     * The value a request sends a tag set in, {@code headerValue}, the header {@code name} as sent, empty too, or
     * where the request has no such header, the first query parameter of that name, which an SDK presigner hoists the
     * header into while signing only {@code host}; null where it has neither. The handler applying the tags and IAM
     * checking them both read it here, so they read the same value.
     */
    public static String headerOrQuery(String headerValue, Map<String, List<String>> query, String name) {
        if (headerValue != null || query == null) {
            return headerValue;
        }
        List<String> values = query.get(name);
        return values == null || values.isEmpty() ? null : values.getFirst();
    }

    private static String decode(String component) {
        try {
            return URLDecoder.decode(component, StandardCharsets.UTF_8);
        } catch (IllegalArgumentException e) {
            throw new AwsException("InvalidArgument",
                    "The x-amz-tagging header is malformed: invalid percent-encoding.", 400);
        }
    }
}
