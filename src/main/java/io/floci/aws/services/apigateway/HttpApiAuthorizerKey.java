package io.floci.aws.services.apigateway;

import java.util.List;

/**
 * What an HTTP API's Lambda authorizer result is kept under: the authorizer as it is configured and the values of its
 * identity sources. The route is part of it only when {@code $context.routeKey} is one of those sources.
 */
public record HttpApiAuthorizerKey(StageScope scope, String authorizerId, String uri, String payloadFormatVersion,
                                   boolean simpleResponses, List<String> identitySources, int ttlSeconds,
                                   List<String> identityValues) implements AuthorizerResultCache.Key {

    public HttpApiAuthorizerKey {
        identitySources = List.copyOf(identitySources);
        identityValues = List.copyOf(identityValues);
    }
}
