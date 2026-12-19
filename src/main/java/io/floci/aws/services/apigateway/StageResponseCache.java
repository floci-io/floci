package io.floci.aws.services.apigateway;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The cached responses of REST API stages. Each stage's cache cluster has its own, as on AWS, so one stage
 * never answers from another's entries. A cache is dropped when its cluster goes: turned off, resized (AWS
 * replaces the cluster, and "All existing cached data is deleted"), or its stage or API deleted.
 */
final class StageResponseCache {

    record Scope(String accountId, String region, String apiId, String stageName) { }

    /** A cached integration response and when it expires, in epoch milliseconds. */
    record CachedResponse(int status, Object entity, Map<String, String> headers, long expiresAt) { }

    private final Map<Scope, Map<String, CachedResponse>> stages = new ConcurrentHashMap<>();

    /**
     * The entries of the stage's current cache. A request that took them before the cache was dropped stores
     * its response in the dropped map, which nothing reads again, so it cannot refill the new cache.
     */
    Map<String, CachedResponse> entries(Scope scope) {
        return stages.computeIfAbsent(scope, ignored -> new ConcurrentHashMap<>());
    }

    void drop(Scope scope) {
        stages.remove(scope);
    }

    void dropApi(String accountId, String region, String apiId) {
        stages.keySet().removeIf(scope -> scope.accountId().equals(accountId) && scope.region().equals(region)
                && scope.apiId().equals(apiId));
    }

    void clear() {
        stages.clear();
    }
}
