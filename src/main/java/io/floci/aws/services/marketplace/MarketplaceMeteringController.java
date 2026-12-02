package io.floci.aws.services.marketplace;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.core.Response;
import tools.jackson.databind.JsonNode;

/** Service-specific controller invoked by the shared AWS JSON protocol handler. */
@ApplicationScoped
public class MarketplaceMeteringController {
    private final MarketplaceMeteringService service;

    @Inject
    public MarketplaceMeteringController(MarketplaceMeteringService service) {
        this.service = service;
    }

    public Response handle(String action, JsonNode request, String region) {
        JsonNode result = service.handle(action, request, region);
        return result == null ? null : Response.ok(result).build();
    }
}
