package io.floci.aws.services.appsync.graphql.auth;

import io.floci.aws.services.appsync.graphql.GraphqlValues;

import java.util.List;
import java.util.Map;

public record AuthRequestInfo(
        String query,
        String operationName,
        Map<String, Object> variables,
        List<String> sourceIp,
        String requestId,
        String accountId,
        String region,
        Map<String, String> requestHeaders,
        String rawBody
) {
    public AuthRequestInfo {
        sourceIp = sourceIp == null ? List.of() : List.copyOf(sourceIp);
        // A request may send a variable as null, which Map.copyOf would reject.
        variables = GraphqlValues.copyOf(variables);
        requestHeaders = requestHeaders == null ? Map.of() : Map.copyOf(requestHeaders);
        rawBody = rawBody == null ? "" : rawBody;
    }
}
