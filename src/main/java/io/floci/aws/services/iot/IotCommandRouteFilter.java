package io.floci.aws.services.iot;

import io.floci.aws.core.common.ResolvedServiceCatalog;
import io.floci.aws.core.common.SignedServiceRoute;
import jakarta.inject.Inject;
import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.container.ContainerRequestFilter;
import jakarta.ws.rs.container.PreMatching;
import jakarta.ws.rs.ext.Provider;

/**
 * Rewrites IoT command requests to an internal prefix before JAX-RS route matching, so their
 * {@code /commands} and {@code /command-executions} paths do not shadow S3 buckets of those names.
 * The IoT Jobs Data Plane's signing name, {@code iot-jobs-data}, belongs to IoT too.
 */
@Provider
@PreMatching
public class IotCommandRouteFilter implements ContainerRequestFilter {

    static final String INTERNAL_PREFIX = "/_iot_commands";

    private final SignedServiceRoute route;

    @Inject
    public IotCommandRouteFilter(ResolvedServiceCatalog catalog) {
        this.route = new SignedServiceRoute(catalog, "iot", INTERNAL_PREFIX,
                SignedServiceRoute.under("/commands").or(SignedServiceRoute.under("/command-executions")));
    }

    @Override
    public void filter(ContainerRequestContext ctx) {
        route.apply(ctx);
    }
}
