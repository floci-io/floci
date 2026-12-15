package io.floci.aws.services.elbv2;

import io.floci.aws.core.common.AwsException;
import jakarta.ws.rs.core.MultivaluedMap;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.Comparator;
import java.util.List;
import java.util.function.Function;

/**
 * The {@code PageSize} and {@code Marker} pair of the ELBv2 Describe operations. Items are listed in the
 * order of a sort key, and the marker is the encoded key of the last item returned, so a page resumes at the
 * first item after it even when that item has since been deleted or the request names an item twice.
 */
record ElbV2Paging<T>(List<T> items, String nextMarker) {

    private static final int MAX_PAGE_SIZE = 400;

    static <T> ElbV2Paging<T> of(MultivaluedMap<String, String> params, List<T> all, Function<T, String> keyOf) {
        int pageSize = pageSize(params.getFirst("PageSize"));
        String after = params.getFirst("Marker") == null ? null : decode(params.getFirst("Marker"));
        List<T> remaining = all.stream()
                .sorted(Comparator.comparing(keyOf))
                .filter(item -> after == null || keyOf.apply(item).compareTo(after) > 0)
                .toList();
        List<T> page = remaining.stream().limit(pageSize).toList();
        String next = page.size() < remaining.size() ? encode(keyOf.apply(page.get(page.size() - 1))) : null;
        return new ElbV2Paging<>(page, next);
    }

    private static int pageSize(String raw) {
        if (raw == null) {
            return Integer.MAX_VALUE;
        }
        int value;
        try {
            value = Integer.parseInt(raw);
        } catch (NumberFormatException e) {
            throw new AwsException("ValidationError", "PageSize must be an integer.", 400);
        }
        ElbV2Service.validateMemberRange(value, "pageSize", 1, MAX_PAGE_SIZE);
        return value;
    }

    private static String encode(String key) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(key.getBytes(StandardCharsets.UTF_8));
    }

    private static String decode(String marker) {
        try {
            return new String(Base64.getUrlDecoder().decode(marker), StandardCharsets.UTF_8);
        } catch (IllegalArgumentException e) {
            throw new AwsException("ValidationError", "Invalid marker.", 400);
        }
    }
}
