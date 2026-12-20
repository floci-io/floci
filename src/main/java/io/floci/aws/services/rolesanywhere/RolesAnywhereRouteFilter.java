package io.floci.aws.services.rolesanywhere;

import io.floci.aws.core.common.ResolvedServiceCatalog;
import io.floci.aws.core.common.SignedServiceRoute;
import jakarta.inject.Inject;
import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.container.ContainerRequestFilter;
import jakarta.ws.rs.container.PreMatching;
import jakarta.ws.rs.ext.Provider;

import java.util.Set;
import java.util.function.Predicate;

/**
 * Đưa request của IAM Roles Anywhere sang tiền tố nội bộ trước khi JAX-RS khớp route,
 * tránh xung đột với các route path-style của S3 và các path tag dùng chung với X-Ray.
 */
@Provider
@PreMatching
public class RolesAnywhereRouteFilter implements ContainerRequestFilter {

    static final String INTERNAL_PREFIX = "/_rolesanywhere";

    private static final Set<String> EXACT_PATHS = Set.of(
            "/put-notifications-settings",
            "/reset-notifications-settings",
            "/ListTagsForResource",
            "/TagResource",
            "/UntagResource"
    );

    private static final Predicate<String> PUBLIC_PATHS = SignedServiceRoute.under("/trustanchors")
            .or(SignedServiceRoute.under("/trustanchor"))
            .or(SignedServiceRoute.under("/profiles"))
            .or(SignedServiceRoute.under("/profile"))
            .or(SignedServiceRoute.under("/crls"))
            .or(SignedServiceRoute.under("/crl"))
            .or(SignedServiceRoute.under("/subjects"))
            .or(SignedServiceRoute.under("/subject"))
            .or(EXACT_PATHS::contains);

    private final SignedServiceRoute route;

    @Inject
    public RolesAnywhereRouteFilter(ResolvedServiceCatalog catalog) {
        this.route = new SignedServiceRoute(catalog, "rolesanywhere", INTERNAL_PREFIX, PUBLIC_PATHS);
    }

    @Override
    public void filter(ContainerRequestContext ctx) {
        route.apply(ctx);
    }
}
