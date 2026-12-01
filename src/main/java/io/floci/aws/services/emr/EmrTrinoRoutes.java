package io.floci.aws.services.emr;

import io.floci.aws.core.common.AppUiRoute;
import io.floci.aws.core.common.AppUiRoutes;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.time.Clock;

/**
 * A cluster's Trino as clients outside the cluster reach it, through Floci, on a host of the cluster's own,
 * {@code <cluster id>.}{@value EmrTrino#HOST_LABEL}{@code .<Floci's host and port>}, as
 * {@link EmrQueryEngineRoutes} routes it. Trino takes a password only where the scheme a client reached it over is
 * HTTPS, through Floci with its TLS on.
 */
@ApplicationScoped
public class EmrTrinoRoutes implements AppUiRoutes {

    private final EmrQueryEngineRoutes routes;

    @Inject
    public EmrTrinoRoutes(EmrService clusters) {
        this(clusters, Clock.systemUTC());
    }

    EmrTrinoRoutes(EmrService clusters, Clock clock) {
        this.routes = new EmrQueryEngineRoutes(EmrTrino.ENGINE, clusters, clock);
    }

    @Override
    public String hostLabel() {
        return routes.hostLabel();
    }

    @Override
    public String service() {
        return routes.service();
    }

    @Override
    public AppUiRoute route(String hostHeader, String scheme) {
        return routes.route(hostHeader, scheme);
    }
}
