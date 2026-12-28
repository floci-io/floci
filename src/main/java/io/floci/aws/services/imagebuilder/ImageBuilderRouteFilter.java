package io.floci.aws.services.imagebuilder;

import io.floci.aws.core.common.ResolvedServiceCatalog;
import io.floci.aws.core.common.SignedServiceRoute;
import jakarta.inject.Inject;
import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.container.ContainerRequestFilter;
import jakarta.ws.rs.container.PreMatching;
import jakarta.ws.rs.ext.Provider;

import java.util.Set;

/**
 * Routes requests signed for EC2 Image Builder under an internal prefix before JAX-RS matching.
 */
@Provider
@PreMatching
public class ImageBuilderRouteFilter implements ContainerRequestFilter {

    static final String INTERNAL_PREFIX = "/_imagebuilder";

    private static final Set<String> ROUTES = Set.of(
            "/CreateInfrastructureConfiguration",
            "/GetInfrastructureConfiguration",
            "/ListInfrastructureConfigurations",
            "/UpdateInfrastructureConfiguration",
            "/DeleteInfrastructureConfiguration",
            "/CreateComponent",
            "/GetComponent",
            "/ListComponents",
            "/ListComponentBuildVersions",
            "/DeleteComponent",
            "/CreateImage",
            "/StartImagePipelineExecution");

    private final SignedServiceRoute route;

    @Inject
    public ImageBuilderRouteFilter(ResolvedServiceCatalog catalog) {
        this.route = new SignedServiceRoute(catalog, ImageBuilderService.SERVICE, INTERNAL_PREFIX,
                ROUTES::contains);
    }

    @Override
    public void filter(ContainerRequestContext ctx) {
        route.apply(ctx);
    }
}
