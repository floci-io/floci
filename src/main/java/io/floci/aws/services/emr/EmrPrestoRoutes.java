package io.floci.aws.services.emr;

import io.floci.aws.core.common.AppUiRoute;
import io.floci.aws.core.common.AppUiRoutes;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.time.Clock;

/**
 * A cluster's PrestoDB as clients outside the cluster reach it, through Floci, on a host of the cluster's own,
 * {@code <cluster id>.}{@value EmrPresto#HOST_LABEL}{@code .<Floci's host and port>}, as {@link EmrQueryEngineRoutes}
 * routes it. PrestoDB takes no password over it, as it takes one only over its own HTTPS ({@link EmrPresto}).
 */
@ApplicationScoped
public class EmrPrestoRoutes implements AppUiRoutes {

    private final EmrQueryEngineRoutes routes;

    @Inject
    public EmrPrestoRoutes(EmrService clusters) {
        this(clusters, Clock.systemUTC());
    }

    EmrPrestoRoutes(EmrService clusters, Clock clock) {
        this.routes = new EmrQueryEngineRoutes(EmrPresto.ENGINE, clusters, clock);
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
