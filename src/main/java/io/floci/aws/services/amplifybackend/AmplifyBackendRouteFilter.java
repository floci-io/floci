package io.floci.aws.services.amplifybackend;

import io.floci.aws.core.common.ResolvedServiceCatalog;
import io.floci.aws.core.common.SignedServiceRoute;
import jakarta.inject.Inject;
import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.container.ContainerRequestFilter;
import jakarta.ws.rs.container.PreMatching;
import jakarta.ws.rs.ext.Provider;

/**
 * Routes requests signed for Amplify Backend under an internal prefix before JAX-RS matching, so a path-style request
 * for an S3 bucket named {@code backend} still reaches S3.
 */
@Provider
@PreMatching
public class AmplifyBackendRouteFilter implements ContainerRequestFilter {

    static final String INTERNAL_PREFIX = "/_amplifybackend";

    private final SignedServiceRoute route;

    @Inject
    public AmplifyBackendRouteFilter(ResolvedServiceCatalog catalog) {
        this.route = new SignedServiceRoute(catalog, AmplifyBackendService.SERVICE, INTERNAL_PREFIX,
                SignedServiceRoute.under("/backend").or(SignedServiceRoute.under("/s3Buckets")));
    }

    @Override
    public void filter(ContainerRequestContext ctx) {
        route.apply(ctx);
    }
}
