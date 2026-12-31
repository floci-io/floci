package io.floci.aws.services.apigateway;

/**
 * An API stage, as the caches kept for each stage are keyed: its response cache and its Lambda authorizer
 * results.
 */
public record StageScope(String accountId, String region, String apiId, String stageName) { }
