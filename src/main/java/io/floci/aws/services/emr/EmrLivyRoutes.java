package io.floci.aws.services.emr;

import io.floci.aws.core.common.AppUiRoute;
import io.floci.aws.core.common.AppUiRoutes;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.time.Clock;

/**
 * A cluster's Livy server as a client outside the cluster reaches it, through Floci, on a host of the cluster's own,
 * {@code <cluster id>.}{@value EmrLivy#HOST_LABEL}{@code .<Floci's host and port>}, as EMR's clients reach it on the
 * primary node, "http://master-public-dns-name:8998/": no AWS API gives an address for it. A client of Livy's REST API
 * takes the host's URL as its server's. {@link EmrClusterHostRoutes} routes it once the server answers, and starts it
 * where none has run ({@link EmrService#startLivyServer}).
 */
@ApplicationScoped
public class EmrLivyRoutes implements AppUiRoutes {

    private final EmrClusterHostRoutes routes;

    @Inject
    public EmrLivyRoutes(EmrService clusters) {
        this(clusters, Clock.systemUTC());
    }

    EmrLivyRoutes(EmrService clusters, Clock clock) {
        this.routes = new EmrClusterHostRoutes(EmrLivy.HOST_LABEL, EmrLivy.APPLICATION, clusters::livyCluster,
                (clusterId, port) -> clusters.livyInterface(clusterId), clusters::startLivyServer, clock);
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
