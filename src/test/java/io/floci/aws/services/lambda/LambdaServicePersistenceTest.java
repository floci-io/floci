package io.floci.aws.services.lambda;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.lambda.model.FunctionEventInvokeConfig;
import io.floci.aws.services.lambda.model.LambdaFunction;
import io.floci.aws.services.lambda.zip.CodeStore;
import io.floci.aws.services.lambda.zip.ZipExtractor;
import io.floci.core.storage.InMemoryStorage;
import io.floci.core.storage.StorageBackend;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Verifies version counters and event-invoke configs survive a restart. Two service
 * instances share the same {@link StorageFactory} backend; the second simulates a
 * process restart reloading from disk. Without the counter persisting, PublishVersion
 * after a restart re-issues already-used version numbers. The counter also outlives its
 * function, so one created again under the same name goes on with the next number.
 */
class LambdaServicePersistenceTest {

    private static final String REGION = "us-east-1";
    private static final String ACCOUNT_ID = "000000000000";

    @Test
    void publishVersionContinuesNumberingAfterRestart() {
        SharedStorageFactory storage = new SharedStorageFactory();
        LambdaFunctionStore store = new LambdaFunctionStore(storage);

        LambdaService first = serviceWithStorage(store, storage);
        first.createFunction(REGION, baseRequest("versioned-fn"));
        // Distinct descriptions so each call is a real publish. PublishVersion no longer creates a
        // version when nothing has changed since the last one (#2822), and this test is about the
        // version counter surviving a restart, not about that de-duplication.
        assertEquals("1", first.publishVersion(REGION, "versioned-fn", "one").getVersion());
        assertEquals("2", first.publishVersion(REGION, "versioned-fn", "two").getVersion());

        LambdaService reloaded = serviceWithStorage(store, storage);
        LambdaFunction third = reloaded.publishVersion(REGION, "versioned-fn", "three");
        assertEquals("3", third.getVersion());
        assertTrue(third.getFunctionArn().endsWith(":3"));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void publishVersionContinuesNumberingAfterDeleteAndRecreate(boolean restartInBetween) {
        SharedStorageFactory storage = new SharedStorageFactory();
        LambdaFunctionStore store = new LambdaFunctionStore(storage);
        LambdaService service = serviceWithStorage(store, storage);
        service.createFunction(REGION, baseRequest("reborn-fn"));
        assertEquals("1", service.publishVersion(REGION, "reborn-fn", "one").getVersion());
        assertEquals("2", service.publishVersion(REGION, "reborn-fn", "two").getVersion());
        service.deleteFunction(REGION, "reborn-fn");

        if (restartInBetween) {
            service = serviceWithStorage(new LambdaFunctionStore(storage), storage);
        }
        service.createFunction(REGION, baseRequest("reborn-fn"));
        LambdaFunction published = service.publishVersion(REGION, "reborn-fn", "three");

        assertEquals("3", published.getVersion());
        assertTrue(published.getFunctionArn().endsWith(":function:reborn-fn:3"), published.getFunctionArn());
        assertEquals(List.of("$LATEST", "3"), service.listVersionsByFunction(REGION, "reborn-fn").stream()
                .map(LambdaFunction::getVersion).toList(), "the deleted function's versions must stay gone");
    }

    @Test
    void createWithPublishContinuesTheNumberingOfTheDeletedFunction() {
        SharedStorageFactory storage = new SharedStorageFactory();
        LambdaService service = serviceWithStorage(new LambdaFunctionStore(storage), storage);
        Map<String, Object> request = baseRequest("reborn-publish-fn");
        request.put("Publish", true);
        assertEquals("1", service.createFunction(REGION, request).getVersion());
        service.deleteFunction(REGION, "reborn-publish-fn");

        assertEquals("2", service.createFunction(REGION, request).getVersion());
    }

    @Test
    void aPreAccountCounterOutlivesTheFunctionUntilTheNextPublishMigratesIt() {
        SharedStorageFactory storage = new SharedStorageFactory();
        LambdaService service = serviceWithStorage(new LambdaFunctionStore(storage), storage);
        String legacyKey = REGION + "::legacy-reborn-fn";
        service.createFunction(REGION, baseRequest("legacy-reborn-fn"));
        service.versionCounters().put(legacyKey, 3);
        service.deleteFunction(REGION, "legacy-reborn-fn");

        LambdaFunction recreated = service.createFunction(REGION, baseRequest("legacy-reborn-fn"));

        assertEquals("4", service.publishVersion(REGION, "legacy-reborn-fn", null).getVersion());
        assertNull(service.versionCounters().get(legacyKey));
        assertEquals(4, service.versionCounters().get(LambdaService.versionCounterKey(REGION, recreated)));
    }

    @Test
    void durableConfigSurvivesRestartAndJsonRoundTrip() throws Exception {
        SharedStorageFactory storage = new SharedStorageFactory();
        LambdaFunctionStore store = new LambdaFunctionStore(storage);

        LambdaService first = serviceWithStorage(store, storage);
        Map<String, Object> request = baseRequest("durable-fn");
        request.put("DurableConfig", Map.of("ExecutionTimeout", 3600));
        first.createFunction(REGION, request);

        LambdaService reloaded = serviceWithStorage(store, storage);
        LambdaFunction fn = reloaded.getFunction(REGION, "durable-fn");
        ObjectMapper mapper = JacksonConfig.jsonMapper();
        LambdaFunction copy = mapper.readValue(mapper.writeValueAsString(fn), LambdaFunction.class);
        for (LambdaFunction function : List.of(fn, copy)) {
            assertTrue(function.isDurable());
            assertEquals(3600, function.getDurableExecutionTimeout());
            assertEquals(14, function.getDurableRetentionPeriodInDays());
        }
    }

    @Test
    void eventInvokeConfigSurvivesRestartIncludingUpdates() {
        SharedStorageFactory storage = new SharedStorageFactory();
        LambdaFunctionStore store = new LambdaFunctionStore(storage);

        LambdaService first = serviceWithStorage(store, storage);
        first.createFunction(REGION, baseRequest("cfg-fn"));
        first.putEventInvokeConfig(REGION, "cfg-fn", null,
                new HashMap<>(Map.of("MaximumRetryAttempts", 2, "MaximumEventAgeInSeconds", 120)));
        // updateEventInvokeConfig mutates in place — the re-put must reach the backend
        first.updateEventInvokeConfig(REGION, "cfg-fn", null,
                new HashMap<>(Map.of("MaximumRetryAttempts", 0)));

        LambdaService reloaded = serviceWithStorage(store, storage);
        FunctionEventInvokeConfig cfg = reloaded.getEventInvokeConfig(REGION, "cfg-fn", null);
        assertEquals(0, cfg.getMaximumRetryAttempts());
        assertEquals(120, cfg.getMaximumEventAgeInSeconds());
        assertTrue(cfg.getLastModifiedSeconds() > 0,
                "LastModified must round-trip through persisted JSON");
    }

    @Test
    void deletedEventInvokeConfigDoesNotReappearAfterRestart() {
        SharedStorageFactory storage = new SharedStorageFactory();
        LambdaFunctionStore store = new LambdaFunctionStore(storage);

        LambdaService first = serviceWithStorage(store, storage);
        first.createFunction(REGION, baseRequest("gone-fn"));
        first.putEventInvokeConfig(REGION, "gone-fn", null,
                new HashMap<>(Map.of("MaximumRetryAttempts", 1)));
        first.deleteEventInvokeConfig(REGION, "gone-fn", null);

        LambdaService reloaded = serviceWithStorage(store, storage);
        assertThrows(Exception.class, () -> reloaded.getEventInvokeConfig(REGION, "gone-fn", null));
    }

    private static LambdaService serviceWithStorage(LambdaFunctionStore store, StorageFactory storage) {
        LambdaService service = new LambdaService(store, new WarmPool(),
                new CodeStore(Path.of("target/test-data/lambda-code")),
                new ZipExtractor(), null, new RegionResolver(REGION, "000000000000"), storage);
        service.initializeStorage();
        return service;
    }

    private static Map<String, Object> baseRequest(String name) {
        return new HashMap<>(Map.of(
                "FunctionName", name,
                "Runtime", "nodejs20.x",
                "Role", "arn:aws:iam::000000000000:role/test-role",
                "Handler", "index.handler"
        ));
    }

    private static final class SharedStorageFactory extends StorageFactory {
        private final Map<String, StorageBackend<String, ?>> stores = new HashMap<>();

        private SharedStorageFactory() {
            super(null, null);
        }

        @Override
        @SuppressWarnings("unchecked")
        public <V> AccountAwareStorageBackend<V> create(String serviceName,
                                                    String fileName,
                                                    TypeReference<Map<String, V>> typeReference) {
            // Wrap like the production factory does so the tests exercise the
            // account-prefixed key space, not a bare backend.
            return (AccountAwareStorageBackend<V>) stores.computeIfAbsent(fileName,
                    ignored -> AccountAwareStorageBackend.inMemory(ACCOUNT_ID));
        }
    }
}
