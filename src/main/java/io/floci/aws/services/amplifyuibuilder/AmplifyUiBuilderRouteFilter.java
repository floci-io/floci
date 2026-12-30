package io.floci.aws.services.amplifyuibuilder;

import io.floci.aws.core.common.ResolvedServiceCatalog;
import io.floci.aws.core.common.SignedServiceRoute;
import jakarta.inject.Inject;
import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.container.ContainerRequestFilter;
import jakarta.ws.rs.container.PreMatching;
import jakarta.ws.rs.ext.Provider;

/**
 * Routes requests signed for UI Builder under an internal prefix before JAX-RS matching, so a path-style request for
 * an S3 bucket named {@code app}, {@code export} or {@code tokens} still reaches S3.
 */
@Provider
@PreMatching
public class AmplifyUiBuilderRouteFilter implements ContainerRequestFilter {

    static final String INTERNAL_PREFIX = "/_amplifyuibuilder";

    private final SignedServiceRoute route;

    @Inject
    public AmplifyUiBuilderRouteFilter(ResolvedServiceCatalog catalog) {
        this.route = new SignedServiceRoute(catalog, AmplifyUiBuilderService.SERVICE, INTERNAL_PREFIX,
                SignedServiceRoute.under("/app").or(SignedServiceRoute.under("/export"))
                        .or(SignedServiceRoute.under("/tokens")));
    }

    @Override
    public void filter(ContainerRequestContext ctx) {
        route.apply(ctx);
    }
}
