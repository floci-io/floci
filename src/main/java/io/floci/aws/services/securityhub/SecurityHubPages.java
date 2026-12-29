package io.floci.aws.services.securityhub;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.Base64Url;
import io.floci.aws.core.common.Digests;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.core.common.Pagination;
import tools.jackson.databind.JsonNode;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.function.Function;

/** The pages of Security Hub's lists: up to 100 items, with tokens tied to the list they continue. */
final class SecurityHubPages {

    private static final int MAX_SIZE = 100;

    private SecurityHubPages() {
    }

    /** As the other one, for an operation that carries {@code MaxResults} and {@code NextToken} in its body. */
    static <T> PaginatedResult<T> page(List<T> items, Function<T, String> cursorOf, JsonNode request, String scope) {
        return page(items, cursorOf, Pagination.parseMaxResults(request, "MaxResults", "InvalidInputException"),
                Pagination.parseNextToken(request, "NextToken", "InvalidInputException"), scope);
    }

    /** One page of {@code items}, which are in the order of their cursors; {@code scope} names the list. */
    static <T> PaginatedResult<T> page(List<T> items, Function<T, String> cursorOf, Integer maxResults,
                                       String nextToken, String scope) {
        if (maxResults != null) {
            checkSize(maxResults);
        }
        if (nextToken != null && nextToken.isEmpty()) {
            throw invalidToken();
        }
        return Pagination.paginate(items, cursorOf, maxResults == null ? MAX_SIZE : maxResults, nextToken,
                "securityhub:" + Base64Url.encode(Digests.sha256(scope.getBytes(StandardCharsets.UTF_8))),
                token -> invalidToken());
    }

    static void checkSize(long maxResults) {
        if (maxResults > MAX_SIZE) {
            throw SecurityHubService.invalid("Invalid parameter 'MaxResults'. '" + maxResults
                    + "' is greater than maximum value: " + MAX_SIZE + ".");
        }
        if (maxResults < 1) {
            throw SecurityHubService.invalid("Invalid parameter 'MaxResults'. '" + maxResults
                    + "' is less than minimum value: '1'.");
        }
    }

    private static AwsException invalidToken() {
        return SecurityHubService.invalid("NextToken is invalid.");
    }
}
