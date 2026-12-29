package io.floci.aws.services.amplifygen3;

import io.floci.aws.core.common.ResolvedServiceCatalog;
import io.floci.aws.core.common.SignedServiceRoute;
import jakarta.inject.Inject;
import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.container.ContainerRequestFilter;
import jakarta.ws.rs.container.PreMatching;
import jakarta.ws.rs.ext.Provider;

/**
 * Routes requests signed for Amplify Gen 3 under an internal prefix before JAX-RS matching: Amplify Hosting has
 * {@code /apps} too, and S3 a path-style request for a bucket of either name.
 */
@Provider
@PreMatching
public class AmplifyGen3RouteFilter implements ContainerRequestFilter {

    static final String INTERNAL_PREFIX = "/_amplifygen3";

    private final SignedServiceRoute route;

    @Inject
    public AmplifyGen3RouteFilter(ResolvedServiceCatalog catalog) {
        this.route = new SignedServiceRoute(catalog, AmplifyGen3Service.SERVICE, INTERNAL_PREFIX,
                SignedServiceRoute.under("/apps").or(SignedServiceRoute.under("/domains"))
                        .or(SignedServiceRoute.under("/source-uploads"))
                        .or(SignedServiceRoute.under("/violations")).or(SignedServiceRoute.under("/runtime"))
                        .or(SignedServiceRoute.under("/network-connectors"))
                        .or(SignedServiceRoute.under("/integration-types"))
                        .or(SignedServiceRoute.under("/integration-configurations"))
                        .or(SignedServiceRoute.under("/integration-connections"))
                        .or(SignedServiceRoute.under("/git-connections"))
                        .or(SignedServiceRoute.under("/branches")));
    }

    @Override
    public void filter(ContainerRequestContext ctx) {
        route.apply(ctx);
    }
}
