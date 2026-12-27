package io.floci.aws.services.marketplace;

import io.floci.aws.core.common.ResolvedServiceCatalog;
import io.floci.aws.core.common.SignedServiceRoute;
import jakarta.inject.Inject;
import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.container.ContainerRequestFilter;
import jakarta.ws.rs.container.PreMatching;
import jakarta.ws.rs.ext.Provider;

import java.util.Set;

/**
 * Rewrites Marketplace Reporting requests to an internal prefix before JAX-RS route matching: Bedrock serves the same
 * {@code /tagResource}, {@code /untagResource} and {@code /listTagsForResource}, so only a request signed for
 * {@code aws-marketplace} is moved and any other keeps its path.
 */
@Provider
@PreMatching
public class MarketplaceReportingRouteFilter implements ContainerRequestFilter {

    static final String INTERNAL_PREFIX = "/_marketplace-reporting";

    /** The paths of the operations this service serves, as AWS declares them. */
    static final Set<String> SERVED_PATHS = Set.of("/getBuyerDashboard", "/createDataSubscription",
            "/getDataSubscription", "/listDataSubscriptions", "/deleteDataSubscription", "/tagResource",
            "/untagResource", "/listTagsForResource");

    private final SignedServiceRoute route;

    @Inject
    public MarketplaceReportingRouteFilter(ResolvedServiceCatalog catalog) {
        this.route = new SignedServiceRoute(catalog, "marketplace", INTERNAL_PREFIX, SERVED_PATHS::contains);
    }

    @Override
    public void filter(ContainerRequestContext ctx) {
        route.apply(ctx);
    }
}
