package io.floci.aws.services.marketplace;

import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.core.lifecycle.Resettable;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;

/**
 * The successful integration calls an account made for its products, which the seller testing frameworks look for.
 * Only the last call of each operation, product code and dimension is kept.
 */
@ApplicationScoped
public class MarketplaceIntegrationCalls implements Resettable {
    private final ObjectMapper mapper;
    private final AccountAwareStorageBackend<JsonNode> calls;

    @Inject
    public MarketplaceIntegrationCalls(StorageFactory factory, ObjectMapper mapper) {
        this(mapper, factory.create("marketplace", "marketplace-integration-calls.json",
                new TypeReference<Map<String, JsonNode>>() {}));
    }

    MarketplaceIntegrationCalls(ObjectMapper mapper, AccountAwareStorageBackend<JsonNode> calls) {
        this.mapper = mapper;
        this.calls = calls;
    }

    void record(String operation, String productCode, Instant at) {
        put(operation + "|" + productCode, null, at);
    }

    void recordUsage(String operation, String productCode, String dimension, Instant at) {
        put(usagePrefix(operation, productCode) + dimension, dimension, at);
    }

    Optional<Instant> lastCall(String operation, String productCode) {
        return calls.get(operation + "|" + productCode).map(MarketplaceIntegrationCalls::calledAt);
    }

    /** When each dimension was last metered for the product with the operation. */
    Map<String, Instant> lastUsage(String operation, String productCode) {
        String prefix = usagePrefix(operation, productCode);
        Map<String, Instant> usage = new HashMap<>();
        for (JsonNode call : calls.scan(key -> key.startsWith(prefix))) {
            usage.put(JsonNodes.asText(call.path("Dimension")), calledAt(call));
        }
        return usage;
    }

    private void put(String key, String dimension, Instant at) {
        calls.put(key, mapper.createObjectNode()
                .put("Dimension", dimension)
                .put("CalledAt", at.toString()));
    }

    private static String usagePrefix(String operation, String productCode) {
        return operation + "|" + productCode + "|";
    }

    private static Instant calledAt(JsonNode call) {
        return Instant.parse(JsonNodes.asText(call.path("CalledAt")));
    }

    @Override
    public void clear() {
        calls.clear();
    }
}
