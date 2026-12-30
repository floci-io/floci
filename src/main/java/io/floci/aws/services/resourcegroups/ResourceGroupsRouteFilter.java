package io.floci.aws.services.resourcegroups;

import io.floci.aws.core.common.ResolvedServiceCatalog;
import io.floci.aws.core.common.SignedServiceRoute;
import jakarta.inject.Inject;
import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.container.ContainerRequestFilter;
import jakarta.ws.rs.container.PreMatching;
import jakarta.ws.rs.ext.Provider;

import java.util.Set;
import java.util.function.Predicate;

@Provider
@PreMatching
public class ResourceGroupsRouteFilter implements ContainerRequestFilter {
    static final String INTERNAL_PREFIX = "/_rg";
    private static final Set<String> PUBLIC_PATHS = Set.of(
            "/groups", "/groups-list", "/get-group", "/get-group-query", "/delete-group", "/group-resources",
            "/list-group-resources", "/update-group", "/update-group-query", "/get-group-configuration",
            "/put-group-configuration", "/ungroup-resources", "/get-account-settings", "/update-account-settings");
    private static final Predicate<String> RESOURCES = SignedServiceRoute.under("/resources");
    private final SignedServiceRoute route;

    @Inject
    public ResourceGroupsRouteFilter(ResolvedServiceCatalog catalog) {
        route = new SignedServiceRoute(catalog, "resource-groups", INTERNAL_PREFIX,
                path -> PUBLIC_PATHS.contains(path) || RESOURCES.test(path));
    }

    @Override
    public void filter(ContainerRequestContext ctx) {
        route.apply(ctx);
    }
}
