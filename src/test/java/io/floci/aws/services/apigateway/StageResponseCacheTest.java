package io.floci.aws.services.apigateway;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.config.TlsCertificateManager;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.apigateway.ApiGatewayService.StageWithResponseCache;
import io.floci.aws.services.apigateway.StageResponseCache.CachedResponse;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.when;

class StageResponseCacheTest {

    private static final String ACCOUNT = "000000000000";
    private static final String REGION = "us-east-1";
    private static final CachedResponse RESPONSE = new CachedResponse(200, "{}", Map.of(), Long.MAX_VALUE);

    @Test
    void aResponseStoredAfterADropDoesNotReachTheNewCache() {
        StageResponseCache cache = new StageResponseCache();
        StageScope stage = new StageScope(ACCOUNT, "us-east-1", "api", "test");
        Map<String, CachedResponse> taken = cache.entries(stage);

        cache.drop(stage);
        taken.put("key", RESPONSE);

        assertTrue(cache.entries(stage).isEmpty());
    }

    @Test
    void droppingAnApiDropsEachOfItsStagesAndNothingElse() {
        StageResponseCache cache = new StageResponseCache();
        StageScope test = new StageScope(ACCOUNT, "us-east-1", "api", "test");
        StageScope prod = new StageScope(ACCOUNT, "us-east-1", "api", "prod");
        StageScope otherApi = new StageScope(ACCOUNT, "us-east-1", "other", "test");
        StageScope otherRegion = new StageScope(ACCOUNT, "eu-west-1", "api", "test");
        StageScope otherAccount = new StageScope("111111111111", "us-east-1", "api", "test");
        for (StageScope scope : new StageScope[] {test, prod, otherApi, otherRegion, otherAccount}) {
            cache.entries(scope).put("key", RESPONSE);
        }

        cache.dropApi(ACCOUNT, "us-east-1", "api");

        assertTrue(cache.entries(test).isEmpty());
        assertTrue(cache.entries(prod).isEmpty());
        assertEquals(RESPONSE, cache.entries(otherApi).get("key"));
        assertEquals(RESPONSE, cache.entries(otherRegion).get("key"));
        assertEquals(RESPONSE, cache.entries(otherAccount).get("key"));
    }

    /**
     * The stage is deleted and created again right after the request's {@code read}th read of it, as a write landing
     * while the request runs would be. The response the request then stores may reach the new cache only if the
     * request read the new stage.
     */
    @ParameterizedTest
    @ValueSource(ints = {1, 2})
    void aStageCreatedAgainWhileARequestReadsItGetsNoResponseOfTheOldStage(int read) {
        AtomicInteger readsUntilRecreate = new AtomicInteger();
        AtomicReference<Runnable> recreate = new AtomicReference<>();
        ApiGatewayService service = service(() -> {
            if (readsUntilRecreate.get() > 0 && readsUntilRecreate.decrementAndGet() == 0) {
                recreate.get().run();
            }
        });
        String apiId = apiWithACachedStage(service);
        String deploymentId = service.getStage(REGION, apiId, "test").getDeploymentId();
        recreate.set(() -> {
            service.deleteStage(REGION, apiId, "test");
            service.createStage(REGION, apiId, Map.of("stageName", "test", "deploymentId", deploymentId,
                    "variables", Map.of("v", "2")));
        });

        readsUntilRecreate.set(read);
        StageWithResponseCache inFlight = service.stageWithResponseCache(REGION, apiId, "test");
        if (readsUntilRecreate.getAndSet(0) > 0) {
            // The request read its stage fewer times: the write lands after its last read.
            recreate.get().run();
        }
        inFlight.responseCache().put("key", RESPONSE);

        StageWithResponseCache next = service.stageWithResponseCache(REGION, apiId, "test");
        assertEquals("2", next.stage().getVariables().get("v"));
        if (next.responseCache().containsKey("key")) {
            assertEquals("2", inFlight.stage().getVariables().get("v"), "an old stage's response reached the new cache");
        }
    }

    /** A service over in-memory stores whose stage store runs {@code afterStageRead} each time a read returns. */
    private static ApiGatewayService service(Runnable afterStageRead) {
        StorageFactory factory = mock(StorageFactory.class);
        when(factory.create(anyString(), anyString(), any())).thenAnswer(invocation -> {
            AccountAwareStorageBackend<Object> backend = AccountAwareStorageBackend.inMemory(ACCOUNT);
            if (!"apigateway-stages.json".equals(invocation.getArgument(1))) {
                return backend;
            }
            AccountAwareStorageBackend<Object> stages = spy(backend);
            doAnswer(read -> {
                Object stage = read.callRealMethod();
                afterStageRead.run();
                return stage;
            }).when(stages).get(anyString());
            return stages;
        });
        return new ApiGatewayService(factory, mock(EmulatorConfig.class), mock(TlsCertificateManager.class),
                new RegionResolver(REGION, ACCOUNT));
    }

    /** A REST API with a MOCK GET / and a stage "test" whose cache cluster is on. */
    private static String apiWithACachedStage(ApiGatewayService service) {
        String apiId = service.createRestApi(REGION, Map.of("name", "cache")).getId();
        String rootId = service.getResources(REGION, apiId).get(0).getId();
        service.putMethod(REGION, apiId, rootId, "GET", Map.of("authorizationType", "NONE"));
        service.putIntegration(REGION, apiId, rootId, "GET", Map.of("type", "MOCK"));
        service.createDeployment(REGION, apiId, Map.of("stageName", "test", "cacheClusterEnabled", true,
                "cacheClusterSize", "0.5"));
        return apiId;
    }
}
