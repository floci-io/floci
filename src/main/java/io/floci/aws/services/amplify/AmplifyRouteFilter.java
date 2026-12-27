package io.floci.aws.services.amplify;

import io.floci.aws.core.common.ResolvedServiceCatalog;
import io.floci.aws.core.common.SignedServiceRoute;
import jakarta.inject.Inject;
import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.container.ContainerRequestFilter;
import jakarta.ws.rs.container.PreMatching;
import jakarta.ws.rs.ext.Provider;

/**
 * Routes requests signed for Amplify under an internal prefix before JAX-RS matching, so a path-style request for an
 * S3 bucket named {@code apps}, {@code webhooks} or {@code artifacts} still reaches S3.
 */
@Provider
@PreMatching
public class AmplifyRouteFilter implements ContainerRequestFilter {

    static final String INTERNAL_PREFIX = "/_amplify";

    private final SignedServiceRoute route;

    @Inject
    public AmplifyRouteFilter(ResolvedServiceCatalog catalog) {
        this.route = new SignedServiceRoute(catalog, AmplifyService.SERVICE, INTERNAL_PREFIX,
                SignedServiceRoute.under("/apps").or(SignedServiceRoute.under("/webhooks"))
                        .or(SignedServiceRoute.under("/artifacts")));
    }

    @Override
    public void filter(ContainerRequestContext ctx) {
        route.apply(ctx);
    }
}
