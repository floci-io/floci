package io.floci.aws.services.iot;

import io.floci.aws.core.common.ResolvedServiceCatalog;
import io.floci.aws.core.common.SignedServiceRoute;
import jakarta.inject.Inject;
import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.container.ContainerRequestFilter;
import jakarta.ws.rs.container.PreMatching;
import jakarta.ws.rs.ext.Provider;

/**
 * Rewrites requests for the IoT software package catalog, dynamic thing groups, job templates and
 * commands to an internal prefix before JAX-RS route matching, so their {@code /packages},
 * {@code /package-configuration}, {@code /dynamic-thing-groups}, {@code /job-templates},
 * {@code /commands} and {@code /command-executions} paths do not shadow S3 buckets of those names. The
 * IoT Jobs Data Plane's signing name, {@code iot-jobs-data}, belongs to IoT too.
 */
@Provider
@PreMatching
public class IotPackageRouteFilter implements ContainerRequestFilter {

    static final String INTERNAL_PREFIX = "/_iot_packages";

    private final SignedServiceRoute route;

    @Inject
    public IotPackageRouteFilter(ResolvedServiceCatalog catalog) {
        this.route = new SignedServiceRoute(catalog, "iot", INTERNAL_PREFIX,
                SignedServiceRoute.under("/packages")
                        .or(SignedServiceRoute.under("/package-configuration"))
                        .or(SignedServiceRoute.under("/dynamic-thing-groups"))
                        .or(SignedServiceRoute.under("/job-templates"))
                        .or(SignedServiceRoute.under("/commands"))
                        .or(SignedServiceRoute.under("/command-executions")));
    }

    @Override
    public void filter(ContainerRequestContext ctx) {
        route.apply(ctx);
    }
}
