package io.floci.aws.services.marketplace.model;

import tools.jackson.databind.JsonNode;

/** Immutable snapshot used to validate StartChangeSet idempotent retries. */
public record MarketplaceChangeSetRequest(String clientRequestToken, JsonNode payload) {
    public MarketplaceChangeSetRequest {
        payload = payload == null ? null : payload.deepCopy();
    }

    public boolean matches(JsonNode other) {
        return payload != null && payload.equals(other);
    }
}
