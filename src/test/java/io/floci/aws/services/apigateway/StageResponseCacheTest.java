package io.floci.aws.services.apigateway;

import io.floci.aws.services.apigateway.StageResponseCache.CachedResponse;
import io.floci.aws.services.apigateway.StageResponseCache.Scope;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class StageResponseCacheTest {

    private static final String ACCOUNT = "000000000000";
    private static final CachedResponse RESPONSE = new CachedResponse(200, "{}", Map.of(), Long.MAX_VALUE);

    @Test
    void aResponseStoredAfterADropDoesNotReachTheNewCache() {
        StageResponseCache cache = new StageResponseCache();
        Scope stage = new Scope(ACCOUNT, "us-east-1", "api", "test");
        Map<String, CachedResponse> taken = cache.entries(stage);

        cache.drop(stage);
        taken.put("key", RESPONSE);

        assertTrue(cache.entries(stage).isEmpty());
    }

    @Test
    void droppingAnApiDropsEachOfItsStagesAndNothingElse() {
        StageResponseCache cache = new StageResponseCache();
        Scope test = new Scope(ACCOUNT, "us-east-1", "api", "test");
        Scope prod = new Scope(ACCOUNT, "us-east-1", "api", "prod");
        Scope otherApi = new Scope(ACCOUNT, "us-east-1", "other", "test");
        Scope otherRegion = new Scope(ACCOUNT, "eu-west-1", "api", "test");
        Scope otherAccount = new Scope("111111111111", "us-east-1", "api", "test");
        for (Scope scope : new Scope[] {test, prod, otherApi, otherRegion, otherAccount}) {
            cache.entries(scope).put("key", RESPONSE);
        }

        cache.dropApi(ACCOUNT, "us-east-1", "api");

        assertTrue(cache.entries(test).isEmpty());
        assertTrue(cache.entries(prod).isEmpty());
        assertEquals(RESPONSE, cache.entries(otherApi).get("key"));
        assertEquals(RESPONSE, cache.entries(otherRegion).get("key"));
        assertEquals(RESPONSE, cache.entries(otherAccount).get("key"));
    }
}
