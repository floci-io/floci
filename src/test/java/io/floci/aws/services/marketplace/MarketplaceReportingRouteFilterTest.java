package io.floci.aws.services.marketplace;

import io.floci.aws.core.common.JacksonConfig;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

import java.io.InputStream;
import java.util.Set;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;

class MarketplaceReportingRouteFilterTest {

    /** A route left out of the filter would never reach its controller, which only answers under the prefix. */
    @Test
    void theFilterMovesEveryRouteOfTheModel() throws Exception {
        try (InputStream routes = getClass().getClassLoader().getResourceAsStream("aws/rest-routes.json")) {
            JsonNode operations = JacksonConfig.jsonMapper().readTree(routes)
                    .path("models").path("marketplace-reporting").path("operations");
            Set<String> paths = operations.valueStream()
                    .map(operation -> operation.path("requestUri").asString()).collect(Collectors.toSet());

            assertEquals(paths, MarketplaceReportingRouteFilter.SERVED_PATHS);
        }
    }
}
