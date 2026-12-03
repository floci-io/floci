package io.floci.aws.services.iot;

import io.floci.aws.core.common.ResolvedServiceCatalog;
import io.floci.aws.core.common.SignedServiceRoute;
import jakarta.inject.Inject;
import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.container.ContainerRequestFilter;
import jakarta.ws.rs.container.PreMatching;
import jakarta.ws.rs.ext.Provider;

/**
 * Rewrites IoT dynamic thing group and job template requests to an internal prefix before JAX-RS route
 * matching, so their {@code /dynamic-thing-groups} and {@code /job-templates} paths do not shadow S3
 * buckets of those names.
 */
@Provider
@PreMatching
public class IotDeviceManagementRouteFilter implements ContainerRequestFilter {

    static final String INTERNAL_PREFIX = "/_iot_device_management";

    private final SignedServiceRoute route;

    @Inject
    public IotDeviceManagementRouteFilter(ResolvedServiceCatalog catalog) {
        this.route = new SignedServiceRoute(catalog, "iot", INTERNAL_PREFIX,
                SignedServiceRoute.under("/dynamic-thing-groups").or(SignedServiceRoute.under("/job-templates")));
    }

    @Override
    public void filter(ContainerRequestContext ctx) {
        route.apply(ctx);
    }
}
