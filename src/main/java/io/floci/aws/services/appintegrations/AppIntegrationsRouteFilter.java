package io.floci.aws.services.appintegrations;

import io.floci.aws.core.common.ResolvedServiceCatalog;
import io.floci.aws.core.common.SignedServiceRoute;
import jakarta.annotation.Priority;
import jakarta.inject.Inject;
import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.container.ContainerRequestFilter;
import jakarta.ws.rs.container.PreMatching;
import jakarta.ws.rs.ext.Provider;

/**
 * Rewrites AppIntegrations application requests to an internal prefix before JAX-RS route matching, since AppConfig
 * serves {@code /applications} too. Only a request signed for AppIntegrations is rewritten.
 */
@Provider
@PreMatching
@Priority(5000)
public class AppIntegrationsRouteFilter implements ContainerRequestFilter {

    private static final String INTERNAL_PREFIX = "/_appintegrations";

    private final SignedServiceRoute route;

    @Inject
    public AppIntegrationsRouteFilter(ResolvedServiceCatalog catalog) {
        this.route = new SignedServiceRoute(catalog, AppIntegrationsService.SERVICE, INTERNAL_PREFIX,
                SignedServiceRoute.under("/applications"));
    }

    @Override
    public void filter(ContainerRequestContext ctx) {
        route.apply(ctx);
    }
}
