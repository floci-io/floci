package io.floci.aws.services.elbv2;

import io.floci.aws.core.common.AwsException;
import jakarta.ws.rs.core.MultivaluedMap;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import java.util.function.Function;

/**
 * The {@code PageSize} and {@code Marker} pair of the ELBv2 Describe operations. The marker is the
 * encoded ARN of the last item returned, so a page resumes after that item in the listing's own order
 * (DescribeRules lists by priority).
 */
record ElbV2Paging<T>(List<T> items, String nextMarker) {

    private static final int MAX_PAGE_SIZE = 400;

    static <T> ElbV2Paging<T> of(MultivaluedMap<String, String> params, List<T> all, Function<T, String> arnOf) {
        int pageSize = pageSize(params.getFirst("PageSize"));
        String marker = params.getFirst("Marker");
        int start = 0;
        if (marker != null) {
            String after = decode(marker);
            int position = -1;
            for (int i = 0; i < all.size(); i++) {
                if (arnOf.apply(all.get(i)).equals(after)) {
                    position = i;
                    break;
                }
            }
            if (position < 0) {
                throw invalidMarker();
            }
            start = position + 1;
        }
        int end = (int) Math.min(all.size(), (long) start + pageSize);
        List<T> page = all.subList(start, end);
        String next = end < all.size() ? encode(arnOf.apply(page.get(page.size() - 1))) : null;
        return new ElbV2Paging<>(page, next);
    }

    private static int pageSize(String raw) {
        if (raw == null || raw.isEmpty()) {
            return Integer.MAX_VALUE;
        }
        int value;
        try {
            value = Integer.parseInt(raw);
        } catch (NumberFormatException e) {
            throw new AwsException("ValidationError", "Invalid value '" + raw + "' for 'pageSize'.", 400);
        }
        if (value < 1 || value > MAX_PAGE_SIZE) {
            String bound = value < 1 ? "greater than or equal to 1" : "less than or equal to " + MAX_PAGE_SIZE;
            throw new AwsException("ValidationError", "1 validation error detected: Value '" + value
                    + "' at 'pageSize' failed to satisfy constraint: Member must have value " + bound, 400);
        }
        return value;
    }

    private static String encode(String arn) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(arn.getBytes(StandardCharsets.UTF_8));
    }

    private static String decode(String marker) {
        try {
            return new String(Base64.getUrlDecoder().decode(marker), StandardCharsets.UTF_8);
        } catch (IllegalArgumentException e) {
            throw invalidMarker();
        }
    }

    private static AwsException invalidMarker() {
        return new AwsException("ValidationError", "Invalid marker.", 400);
    }
}
