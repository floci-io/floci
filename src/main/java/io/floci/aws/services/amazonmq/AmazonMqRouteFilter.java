package io.floci.aws.services.amazonmq;

import io.floci.aws.core.common.ResolvedServiceCatalog;
import io.floci.aws.core.common.SignedServiceRoute;
import jakarta.inject.Inject;
import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.container.ContainerRequestFilter;
import jakarta.ws.rs.container.PreMatching;
import jakarta.ws.rs.ext.Provider;

/**
 * Rewrites Amazon MQ configuration requests to an internal prefix before JAX-RS route matching.
 * Amazon MQ and Amazon MSK expose the same {@code /v1/configurations} paths, so their public routes
 * cannot both be registered directly.
 */
@Provider
@PreMatching
public class AmazonMqRouteFilter implements ContainerRequestFilter {

    static final String INTERNAL_PREFIX = "/_amazonmq";
    static final String CONFIGURATIONS = "/v1/configurations";

    private final SignedServiceRoute route;

    @Inject
    public AmazonMqRouteFilter(ResolvedServiceCatalog catalog) {
        this.route = new SignedServiceRoute(catalog, "mq", INTERNAL_PREFIX,
                SignedServiceRoute.under(CONFIGURATIONS));
    }

    @Override
    public void filter(ContainerRequestContext ctx) {
        route.apply(ctx);
    }
}
