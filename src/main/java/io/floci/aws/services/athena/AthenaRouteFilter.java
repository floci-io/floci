package io.floci.aws.services.athena;

import io.floci.aws.core.common.ResolvedServiceCatalog;
import io.floci.aws.core.common.SignedServiceRoute;
import jakarta.annotation.Priority;
import jakarta.inject.Inject;
import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.container.ContainerRequestFilter;
import jakarta.ws.rs.container.PreMatching;
import jakarta.ws.rs.ext.Provider;

/**
 * Rewrites Athena's REST-JSON requests to an internal prefix before JAX-RS route matching. Every
 * route of Athena's model ({@code /workgroups}, {@code /query-executions}, {@code /tags}) is also an
 * S3 path-style bucket path, so registered directly they would collide. Only a request signed for
 * Athena is rewritten; anything else keeps its path and reaches S3.
 *
 * <p>Every path but the root is Athena's when the request is signed for it, so a route Floci does
 * not serve is answered by {@link AthenaRestController} rather than as a missing bucket. The root
 * stays where it is: a JSON 1.1 client posts there with its {@code X-Amz-Target}. So does
 * {@code /service/}, where a Smithy RPC v2 client posts {@code /service/<name>/operation/<op>};
 * Athena's model has no route there.
 */
@Provider
@PreMatching
@Priority(5000)
public class AthenaRouteFilter implements ContainerRequestFilter {

    static final String INTERNAL_PREFIX = "/_athena";
    private static final String RPC_V2_PREFIX = "/service/";

    private final SignedServiceRoute route;

    @Inject
    public AthenaRouteFilter(ResolvedServiceCatalog catalog) {
        this.route = new SignedServiceRoute(catalog, "athena", INTERNAL_PREFIX, AthenaRouteFilter::isRestPath);
    }

    @Override
    public void filter(ContainerRequestContext ctx) {
        route.apply(ctx);
    }

    static boolean isRestPath(String path) {
        return path.length() > 1 && !path.startsWith("/_") && !path.startsWith(RPC_V2_PREFIX);
    }
}
